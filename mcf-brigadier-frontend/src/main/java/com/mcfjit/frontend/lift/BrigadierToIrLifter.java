package com.mcfjit.frontend.lift;

import com.mcfjit.frontend.FrontendOps;
import com.mcfjit.frontend.McArgUnpacker;
import com.mcfjit.frontend.VanillaCommandPayload;
import com.mcfjit.frontend.packrat.fusion.ParameterizedChainBlueprint;
import com.mcfjit.frontend.packrat.fusion.SpineGuardSpec;
import com.mcfjit.frontend.packrat.fusion.SpineHoleSpec;
import com.mcfjit.frontend.packrat.fusion.SpineStageExtractor;
import com.mcfjit.frontend.packrat.fusion.SpineStageView;
import com.mcfjit.frontend.packrat.grammar.EntitySelectorPackratGrammar;
import com.mcfjit.frontend.packrat.grammar.NbtPathPackratGrammar;
import com.mcfjit.frontend.predicate.JsonPredicateLowerer;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.model.AnchorKind;
import com.mcfjit.ir.model.BlockMatcher;
import com.mcfjit.ir.model.Callee;
import com.mcfjit.ir.model.CompareOp;
import com.mcfjit.ir.model.CompiledPath;
import com.mcfjit.ir.model.ConstPool;
import com.mcfjit.ir.model.CoordExpr;
import com.mcfjit.ir.model.DoubleRange;
import com.mcfjit.ir.model.DynamicSelectorSpec;
import com.mcfjit.ir.model.EntityFieldId;
import com.mcfjit.ir.model.EntityRef;
import com.mcfjit.ir.model.EntityRelation;
import com.mcfjit.ir.model.Expr;
import com.mcfjit.ir.model.FunctionKind;
import com.mcfjit.ir.model.IrFunction;
import com.mcfjit.ir.model.IrOp;
import com.mcfjit.ir.model.IrPack;
import com.mcfjit.ir.model.MacroParamSchema;
import com.mcfjit.ir.model.NbtPathChain;
import com.mcfjit.ir.model.NbtValue;
import com.mcfjit.ir.model.NbtValueExpr;
import com.mcfjit.ir.model.NumericType;
import com.mcfjit.ir.model.ObjectiveKind;
import com.mcfjit.ir.model.OpRegistry;
import com.mcfjit.ir.model.Region;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.model.RotExpr;
import com.mcfjit.ir.model.ScoreArithKind;
import com.mcfjit.ir.model.ScoreHolder;
import com.mcfjit.ir.model.ScoreRange;
import com.mcfjit.ir.model.ScoreSlot;
import com.mcfjit.ir.model.SelectorPlan;
import com.mcfjit.ir.model.StateLoc;
import com.mcfjit.ir.model.StorageOpKind;
import com.mcfjit.ir.model.StoreMode;
import com.mcfjit.ir.model.ValueType;
import com.mcfjit.ir.parser.PredicateLowerer;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.context.ContextChain;
import com.mojang.brigadier.context.ParsedCommandNode;
import com.mojang.brigadier.context.StringRange;
import com.mojang.brigadier.tree.ArgumentCommandNode;
import com.mojang.brigadier.tree.LiteralCommandNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * Unified Brigadier-to-Orthogonal-IR-v2 lifter consuming BOTH plain Vanilla {@link ContextChain}s
 * AND Packrat {@link SpineStageView}s produced by {@link SpineStageExtractor} (ADR-1 &amp; ADR-2).
 * <p>
 * Key architectural guarantees:
 * <ul>
 *   <li><b>Zero shadow parsing</b>: reads Brigadier's already-parsed {@link ParsedCommandNode}
 *       sequences and typed argument objects unpacked via {@link McArgUnpacker}.</li>
 *   <li><b>Proven hot commands lifted natively</b>: {@code execute} (all modifier, condition &amp;
 *       store clauses), {@code scoreboard players}, {@code tag}, {@code tp}/{@code teleport},
 *       {@code rotate}, {@code data} ({@code get}/{@code modify}/{@code merge}/{@code remove}),
 *       {@code function}, {@code return} (including {@code return run}), {@code time query},
 *       {@code random}, and {@code item replace entity}.</li>
 *   <li><b>Strictly fail-closed</b>: every node in every stage is verified positionally up to
 *       exact {@code nodes.size()}. Any unrecognized literal, unknown argument type, extra trailing
 *       node (e.g. MC 1.21.5 {@code strict} or MC 26.4 {@code time of <clock>} / {@code if stopwatch}),
 *       or modded command falls back intact to {@link FrontendOps#VANILLA_ACTION} or
 *       {@link FrontendOps#TEMPLATE_ACTION} carrying {@link VanillaCommandPayload} and an
 *       operand-derived {@link EffectSummary}. Modifiers are NEVER silently dropped!</li>
 * </ul>
 */
public final class BrigadierToIrLifter {

    static {
        FrontendOps.ensureRegistered();
    }

    /** Optional configuration bundle for lifting commands and functions. */
    public record LiftOptions(
            Map<String, ObjectiveKind> objectiveKinds,
            Function<ResourceId, JsonPredicateLowerer.ResolvedPredicate> predicateResolver,
            JsonPredicateLowerer predicateLowerer
    ) {
        public static final LiftOptions DEFAULT = new LiftOptions(Map.of(), null, JsonPredicateLowerer.DEFAULT);

        public LiftOptions {
            objectiveKinds = objectiveKinds == null ? Map.of() : Map.copyOf(objectiveKinds);
            predicateLowerer = predicateLowerer == null ? JsonPredicateLowerer.DEFAULT : predicateLowerer;
        }
    }

    /** Function entry item for {@link #liftFunction(ResourceId, List, McArgUnpacker, LiftOptions)}. */
    public sealed interface FunctionEntry<S> permits
            FunctionEntry.PlainCommand,
            FunctionEntry.DynamicMacroLine {

        int sourceLine();
        String rawText();

        record PlainCommand<S>(
                ContextChain<S> chain,
                Object originalUnboundAction,
                String rawText,
                int sourceLine
        ) implements FunctionEntry<S> {
            public PlainCommand {
                Objects.requireNonNull(chain, "chain");
                Objects.requireNonNull(rawText, "rawText");
            }
        }

        /** Dynamic macro line executed via the lock-free Packrat Tier-4 pipeline at runtime. */
        record DynamicMacroLine<S>(
                String rawText,
                List<String> lineVars,
                int sourceLine
        ) implements FunctionEntry<S> {
            public DynamicMacroLine {
                Objects.requireNonNull(rawText, "rawText");
                lineVars = List.copyOf(lineVars == null ? List.of() : lineVars);
            }
        }
    }

    /** Mixed static + stabilized dynamic Packrat entry for Wave R4 whole-function atomic Tier-4 lifting. */
    public sealed interface MixedFunctionEntry<S> permits
            MixedFunctionEntry.Plain,
            MixedFunctionEntry.DynamicSpine {

        int sourceLine();

        record Plain<S>(
                ContextChain<S> chain,
                Object originalUnboundAction,
                String rawText,
                int sourceLine
        ) implements MixedFunctionEntry<S> {
            public Plain {
                Objects.requireNonNull(chain, "chain");
                Objects.requireNonNull(rawText, "rawText");
            }
        }

        record DynamicSpine<S>(
                SpineStageExtractor.ExtractedSpine<S> spine,
                int sourceLine
        ) implements MixedFunctionEntry<S> {
            public DynamicSpine {
                Objects.requireNonNull(spine, "spine");
            }
        }
    }

    private final AtomicInteger localSeq = new AtomicInteger(1);
    private final AtomicInteger callSiteSeq = new AtomicInteger(1);

    // ---- Public Entry Points ----

    /** Lifts a single plain Vanilla {@link ContextChain} into an IR v2 {@link Region}. */
    public <S> Region liftPlainCommand(
            ContextChain<S> chain,
            Object originalUnboundAction,
            String rawCommand,
            int sourceLine,
            McArgUnpacker unpacker,
            LiftOptions options
    ) {
        Objects.requireNonNull(chain, "chain");
        Objects.requireNonNull(unpacker, "unpacker");
        LiftOptions opts = options == null ? LiftOptions.DEFAULT : options;
        String raw = rawCommand != null ? rawCommand : chain.getTopContext().getInput();

        List<CommandContext<S>> rawStages = flattenContextChain(chain);
        List<StageView<S>> views = new ArrayList<>(rawStages.size());
        for (CommandContext<S> st : rawStages) {
            views.add(StageView.ofPlain(st));
        }
        Map<String, MacroParamSchema.MacroParamType> ignoredParams = new LinkedHashMap<>();
        LiftCtx<S> lctx = new LiftCtx<>(unpacker, opts, ignoredParams, false, originalUnboundAction, chain, raw, sourceLine, null, null, Map.of());
        List<IrOp> lifted = liftStageSequence(views, 0, false, false, lctx);
        if (lifted == null) {
            return Region.of(makeWholeChainFallback(lctx, rawStages));
        }
        return new Region(lifted);
    }

    /**
     * Result of lifting one stabilized {@link SpineStageExtractor.ExtractedSpine} (or multi-line
     * spine sequence) into an Orthogonal IR v2 {@link IrFunction} parameterized by synthetic hole
     * slots ({@code __hole_0 .. __hole_{K-1}}).
     *
     * @param blueprintDirectHoleIndices hole indices consumed exclusively by
     *                                   {@link ParameterizedChainBlueprint} that Phase 1 can
     *                                   promote to {@code PARSED_VALUE} (zero double-parse)
     */
    public record LiftedSpineIr(
            IrFunction irFunction,
            boolean fullyNative,
            boolean hasAnyLiftedOp,
            Set<Integer> blueprintDirectHoleIndices
    ) {
        public LiftedSpineIr {
            Objects.requireNonNull(irFunction, "irFunction");
            blueprintDirectHoleIndices = blueprintDirectHoleIndices == null
                    ? Set.of()
                    : Set.copyOf(blueprintDirectHoleIndices);
        }

        /** Optimizes a single line's guard plan by promoting Blueprint-only text holes to {@code PARSED_VALUE}. */
        public SpineGuardSpec.LineGuardPlan optimizeGuardPlan(SpineGuardSpec.LineGuardPlan plan) {
            return plan.promoteHolesToParsedValue(blueprintDirectHoleIndices);
        }
    }

    /**
     * Lifts a single stabilized Packrat {@link SpineStageExtractor.ExtractedSpine} into an
     * Orthogonal IR v2 {@link IrFunction} ready for Tier-4 Parse+IR fusion.
     * <p>
     * Returns {@code null} if the command cannot be lifted (neither its leaf nor an enclosing
     * {@code execute} chain with a frozen leaf lifted cleanly), instructing the caller to remain
     * on Tier-3 ASM Spine cleanly.
     */
    public <S> LiftedSpineIr liftExtractedSpine(
            ResourceId syntheticId,
            SpineStageExtractor.ExtractedSpine<S> extracted,
            int sourceLine,
            McArgUnpacker unpacker,
            LiftOptions options
    ) {
        Objects.requireNonNull(syntheticId, "syntheticId");
        Objects.requireNonNull(extracted, "extracted");
        Objects.requireNonNull(unpacker, "unpacker");
        LiftOptions opts = options == null ? LiftOptions.DEFAULT : options;

        List<StageView<S>> views = new ArrayList<>(extracted.stages().size());
        for (SpineStageView<S> sv : extracted.stages()) {
            views.add(StageView.ofSpine(sv));
        }
        Map<String, MacroParamSchema.MacroParamType> inferred = new LinkedHashMap<>();
        boolean[] conflict = new boolean[1];
        Set<Integer> promotedDirectHoles = new LinkedHashSet<>();
        Map<String, String> canonicalHoles = buildCanonicalHoleAliases(extracted.guardPlan().holes());
        LiftCtx<S> lctx = new LiftCtx<>(
                unpacker, opts, inferred, true, null,
                extracted, extracted.template().rawTemplate(), sourceLine, conflict, promotedDirectHoles, canonicalHoles
        );
        List<IrOp> lifted = liftStageSequence(views, 0, false, false, lctx);
        if (lifted == null || lifted.isEmpty()) {
            return null;
        }

        List<SpineHoleSpec> holes = extracted.guardPlan().holes();
        List<MacroParamSchema> schemas = new ArrayList<>(holes.size());
        for (SpineHoleSpec h : holes) {
            MacroParamSchema.MacroParamType t = promotedDirectHoles.contains(h.holeIndex())
                    ? MacroParamSchema.MacroParamType.ANY
                    : inferred.getOrDefault(h.syntheticParamName(), h.toMacroParamType());
            schemas.add(new MacroParamSchema(h.syntheticParamName(), t));
        }

        boolean fullyNative = !containsFallbackOp(lifted);
        IrFunction fn = new IrFunction(
                syntheticId,
                FunctionKind.STRUCTURED_MACRO,
                schemas,
                new Region(lifted),
                ConstPool.EMPTY,
                "packrat-spine/" + syntheticId.namespace() + "/" + syntheticId.path(),
                List.of("$" + extracted.template().rawTemplate())
        );
        return new LiftedSpineIr(fn, fullyNative, true, promotedDirectHoles);
    }

    /**
     * Lifts an entire multi-line atomic macro function where every line has a stabilized
     * {@link SpineStageExtractor.ExtractedSpine} (with hole indices globally numbered across lines)
     * into a SINGLE {@link IrFunction} enabling cross-line {@code Mem2Reg}/{@code DSE}/{@code LICM}.
     * Returns {@code null} if ANY line fails to lift cleanly.
     */
    public <S> LiftedSpineIr liftExtractedSpineFunction(
            ResourceId fnId,
            List<SpineStageExtractor.ExtractedSpine<S>> lineSpines,
            List<SpineHoleSpec> globalHoles,
            McArgUnpacker unpacker,
            LiftOptions options
    ) {
        Objects.requireNonNull(fnId, "fnId");
        Objects.requireNonNull(lineSpines, "lineSpines");
        Objects.requireNonNull(globalHoles, "globalHoles");
        Objects.requireNonNull(unpacker, "unpacker");
        LiftOptions opts = options == null ? LiftOptions.DEFAULT : options;
        if (lineSpines.isEmpty()) {
            return null;
        }

        List<IrOp> allOps = new ArrayList<>();
        List<String> rawLines = new ArrayList<>(lineSpines.size());
        Map<String, MacroParamSchema.MacroParamType> inferred = new LinkedHashMap<>();
        boolean[] conflict = new boolean[1];
        Set<Integer> promotedDirectHoles = new LinkedHashSet<>();
        Map<String, String> canonicalHoles = buildCanonicalHoleAliases(globalHoles);

        for (int i = 0; i < lineSpines.size(); i++) {
            SpineStageExtractor.ExtractedSpine<S> line = lineSpines.get(i);
            rawLines.add("$" + line.template().rawTemplate());
            List<StageView<S>> views = new ArrayList<>(line.stages().size());
            for (SpineStageView<S> sv : line.stages()) {
                views.add(StageView.ofSpine(sv));
            }
            LiftCtx<S> lctx = new LiftCtx<>(
                    unpacker, opts, inferred, true, null,
                    line, line.template().rawTemplate(), i + 1, conflict, promotedDirectHoles, canonicalHoles
            );
            List<IrOp> lifted = liftStageSequence(views, 0, false, false, lctx);
            if (lifted == null || lifted.isEmpty()) {
                return null;
            }
            allOps.addAll(lifted);
        }

        List<MacroParamSchema> schemas = new ArrayList<>(globalHoles.size());
        for (SpineHoleSpec h : globalHoles) {
            MacroParamSchema.MacroParamType t = promotedDirectHoles.contains(h.holeIndex())
                    ? MacroParamSchema.MacroParamType.ANY
                    : inferred.getOrDefault(h.syntheticParamName(), h.toMacroParamType());
            schemas.add(new MacroParamSchema(h.syntheticParamName(), t));
        }

        boolean fullyNative = !containsFallbackOp(allOps);
        IrFunction fn = new IrFunction(
                fnId,
                FunctionKind.STRUCTURED_MACRO,
                schemas,
                new Region(allOps),
                ConstPool.EMPTY,
                "packrat-spine/" + fnId.namespace() + "/" + fnId.path(),
                rawLines
        );
        return new LiftedSpineIr(fn, fullyNative, true, promotedDirectHoles);
    }

    /**
     * Wave R4 whole-function atomic Tier-4 lifter: lifts an entire mixed static + stabilized
     * dynamic {@code .mcfunction} (preserving exact source order) into ONE single {@link IrFunction}
     * enabling cross-line {@code Mem2Reg}, {@code DSE}, {@code CSE}, and {@code LICM} while
     * hoisting all dynamic lines' guards into Phase 1.
     */
    public <S> LiftedSpineIr liftMixedSpineFunction(
            ResourceId fnId,
            List<MixedFunctionEntry<S>> entries,
            List<SpineHoleSpec> globalHoles,
            McArgUnpacker unpacker,
            LiftOptions options
    ) {
        Objects.requireNonNull(fnId, "fnId");
        Objects.requireNonNull(entries, "entries");
        Objects.requireNonNull(globalHoles, "globalHoles");
        Objects.requireNonNull(unpacker, "unpacker");
        LiftOptions opts = options == null ? LiftOptions.DEFAULT : options;
        if (entries.isEmpty()) {
            return null;
        }

        List<IrOp> allOps = new ArrayList<>();
        List<String> rawLines = new ArrayList<>(entries.size());
        Map<String, MacroParamSchema.MacroParamType> inferred = new LinkedHashMap<>();
        boolean[] conflict = new boolean[1];
        Set<Integer> promotedDirectHoles = new LinkedHashSet<>();
        Map<String, String> canonicalHoles = buildCanonicalHoleAliases(globalHoles);

        for (MixedFunctionEntry<S> entry : entries) {
            if (entry instanceof MixedFunctionEntry.Plain<S> plain) {
                rawLines.add(plain.rawText());
                Region r = liftPlainCommand(
                        plain.chain(), plain.originalUnboundAction(), plain.rawText(),
                        plain.sourceLine(), unpacker, opts);
                allOps.addAll(r.ops());
            } else if (entry instanceof MixedFunctionEntry.DynamicSpine<S> dyn) {
                SpineStageExtractor.ExtractedSpine<S> line = dyn.spine();
                rawLines.add("$" + line.template().rawTemplate());
                List<StageView<S>> views = new ArrayList<>(line.stages().size());
                for (SpineStageView<S> sv : line.stages()) {
                    views.add(StageView.ofSpine(sv));
                }
                LiftCtx<S> lctx = new LiftCtx<>(
                        unpacker, opts, inferred, true, null,
                        line, line.template().rawTemplate(), dyn.sourceLine(), conflict, promotedDirectHoles, canonicalHoles
                );
                List<IrOp> lifted = liftStageSequence(views, 0, false, false, lctx);
                if (lifted == null || lifted.isEmpty()) {
                    return null;
                }
                allOps.addAll(lifted);
            }
        }

        List<MacroParamSchema> schemas = new ArrayList<>(globalHoles.size());
        for (SpineHoleSpec h : globalHoles) {
            MacroParamSchema.MacroParamType t = promotedDirectHoles.contains(h.holeIndex())
                    ? MacroParamSchema.MacroParamType.ANY
                    : inferred.getOrDefault(h.syntheticParamName(), h.toMacroParamType());
            schemas.add(new MacroParamSchema(h.syntheticParamName(), t));
        }

        boolean fullyNative = !containsFallbackOp(allOps);
        IrFunction fn = new IrFunction(
                fnId,
                FunctionKind.STRUCTURED_MACRO,
                schemas,
                new Region(allOps),
                ConstPool.EMPTY,
                "packrat-fn/" + fnId.namespace() + "/" + fnId.path(),
                rawLines
        );
        return new LiftedSpineIr(fn, fullyNative, !allOps.isEmpty(), promotedDirectHoles);
    }

    private static boolean containsFallbackOp(List<IrOp> ops) {
        for (IrOp op : ops) {
            if (op instanceof IrOp.Intrinsic intr
                    && (intr.desc().equals(FrontendOps.VANILLA_ACTION)
                            || intr.desc().equals(FrontendOps.TEMPLATE_ACTION)
                            || intr.desc().equals(OpRegistry.MACRO_TEMPLATE_LINE))) {
                return true;
            }
            for (Region child : op.childRegions()) {
                if (containsFallbackOp(child.ops())) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Lifts an entire {@code .mcfunction} represented as Brigadier plain/template entries into an {@link IrFunction}. */
    public <S> IrFunction liftFunction(
            ResourceId id,
            List<FunctionEntry<S>> entries,
            McArgUnpacker unpacker,
            LiftOptions options
    ) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(entries, "entries");
        Objects.requireNonNull(unpacker, "unpacker");
        LiftOptions opts = options == null ? LiftOptions.DEFAULT : options;

        boolean hasMacro = false;
        boolean hasDynamicOnlyLine = false;
        boolean hasStructuredOp = false;
        boolean[] hasParamTypeConflict = new boolean[1];
        Map<String, MacroParamSchema.MacroParamType> paramTypes = new LinkedHashMap<>();
        List<String> rawLines = new ArrayList<>(entries.size());
        List<IrOp> allOps = new ArrayList<>();

        for (FunctionEntry<S> entry : entries) {
            if (entry instanceof FunctionEntry.PlainCommand<S> pc) {
                rawLines.add(pc.rawText());
                Region r = liftPlainCommand(pc.chain(), pc.originalUnboundAction(), pc.rawText(),
                        pc.sourceLine(), unpacker, opts);
                if (!r.isEmpty()) hasStructuredOp = true;
                allOps.addAll(r.ops());
            } else if (entry instanceof FunctionEntry.DynamicMacroLine<S> dl) {
                hasMacro = true;
                if (isTopLevelDynamicControlFlow(dl.rawText())) {
                    hasDynamicOnlyLine = true;
                }
                rawLines.add(dl.rawText().startsWith("$") ? dl.rawText() : ("$" + dl.rawText()));
                for (String v : dl.lineVars()) {
                    mergeParamType(paramTypes, v, MacroParamSchema.MacroParamType.ANY, hasParamTypeConflict);
                }
                allOps.add(new IrOp.Intrinsic(
                        OpRegistry.MACRO_TEMPLATE_LINE,
                        List.of(Expr.Const.ofString(dl.rawText()), Expr.Const.ofObj(dl.lineVars()),
                                Expr.Const.ofObj(EffectSummary.OPAQUE_BARRIER)),
                        -1, dl.sourceLine()));
            }
        }

        FunctionKind kind = !hasMacro
                ? FunctionKind.PLAIN
                : ((hasParamTypeConflict[0] || (hasDynamicOnlyLine && !hasStructuredOp))
                        ? FunctionKind.DYNAMIC_MACRO
                        : FunctionKind.STRUCTURED_MACRO);

        List<MacroParamSchema> schemas = new ArrayList<>(paramTypes.size());
        for (var e : paramTypes.entrySet()) {
            schemas.add(new MacroParamSchema(e.getKey(), e.getValue()));
        }

        return new IrFunction(
                id,
                kind,
                schemas,
                new Region(allOps),
                ConstPool.EMPTY,
                "data/" + id.namespace() + "/function/" + id.path() + ".mcfunction",
                hasMacro ? rawLines : List.of()
        );
    }

    /**
     * Matches {@code McFunctionParser#isTopLevelDynamicControlFlow}: only dynamic command heads
     * ({@code $(cmd) ...}) or dynamic {@code execute $(...) ...} subcommands without structured ops
     * classify as {@link FunctionKind#DYNAMIC_MACRO}. Normal parameterized commands (e.g.
     * {@code $item ...}, {@code $function ...}, {@code $data ...}) compile as {@link FunctionKind#STRUCTURED_MACRO}
     * and benefit from the 32-entry per-site {@code MacroSiteCache}.
     */
    private static boolean isTopLevelDynamicControlFlow(String rawLine) {
        if (rawLine == null) return true;
        String s = rawLine.trim();
        if (s.startsWith("$")) s = s.substring(1).trim();
        if (s.startsWith("/")) s = s.substring(1).trim();
        if (s.isEmpty()) return true;
        int sp1 = s.indexOf(' ');
        String head = sp1 < 0 ? s : s.substring(0, sp1);
        if (head.contains("$(")) return true;
        if ("execute".equals(head) && sp1 >= 0) {
            String rest = s.substring(sp1 + 1).trim();
            int sp2 = rest.indexOf(' ');
            String second = sp2 < 0 ? rest : rest.substring(0, sp2);
            return second.contains("$(");
        }
        return false;
    }

    // ---- Uniform Stage View (Unifies Plain CommandContext & Packrat SpineStageView) ----

    private interface StageView<S> {
        List<ParsedCommandNode<S>> nodes();
        String rawInput();
        boolean isTemplate();
        boolean isStaticArg(String argName);
        Object staticArgValue(String argName);
        SpineHoleSpec dynamicHole(String argName);
        default CoordExpr dynamicCoordExpr(String argName) { return null; }
        default RotExpr dynamicRotExpr(String argName) { return null; }
        default NbtValueExpr dynamicNbtExpr(String argName) { return null; }
        default SpineStageView.DynamicResourceIdSlot dynamicResourceId(String argName) { return null; }
        default SpineStageView.DynamicScoreRangeSlot dynamicScoreRange(String argName) { return null; }
        default SpineStageView.DynamicDoubleRangeSlot dynamicDoubleRange(String argName) { return null; }
        default SpineStageView.DynamicNbtPathSlot dynamicNbtPath(String argName) { return null; }
        default SpineStageView.DynamicSelectorSlot dynamicSelector(String argName) { return null; }
        CommandContext<S> plainContextOrNull();
        default CommandContext<S> frozenSpineLeafContextOrNull() { return null; }
        default SpineStageView<S> spineStageViewOrNull() { return null; }

        default String sliceOf(ParsedCommandNode<S> pn) {
            StringRange r = pn.getRange();
            String in = rawInput();
            if (in == null || r.getStart() < 0 || r.getEnd() > in.length() || r.getStart() > r.getEnd()) {
                return "";
            }
            return in.substring(r.getStart(), r.getEnd());
        }

        static <S> StageView<S> ofSpine(SpineStageView<S> sv) {
            return new StageView<>() {
                @Override public List<ParsedCommandNode<S>> nodes() { return sv.nodes(); }
                @Override public String rawInput() { return sv.sampleExpandedInput(); }
                @Override public boolean isTemplate() { return true; }
                @Override public boolean isStaticArg(String argName) { return sv.isStaticArg(argName); }
                @Override public Object staticArgValue(String argName) { return sv.staticArgValue(argName); }
                @Override public SpineHoleSpec dynamicHole(String argName) { return sv.dynamicHole(argName); }
                @Override public CoordExpr dynamicCoordExpr(String argName) { return sv.dynamicCoordExpr(argName); }
                @Override public RotExpr dynamicRotExpr(String argName) { return sv.dynamicRotExpr(argName); }
                @Override public NbtValueExpr dynamicNbtExpr(String argName) { return sv.dynamicNbtExpr(argName); }
                @Override public SpineStageView.DynamicResourceIdSlot dynamicResourceId(String argName) { return sv.dynamicResourceId(argName); }
                @Override public SpineStageView.DynamicScoreRangeSlot dynamicScoreRange(String argName) { return sv.dynamicScoreRange(argName); }
                @Override public SpineStageView.DynamicDoubleRangeSlot dynamicDoubleRange(String argName) { return sv.dynamicDoubleRange(argName); }
                @Override public SpineStageView.DynamicNbtPathSlot dynamicNbtPath(String argName) { return sv.dynamicNbtPath(argName); }
                @Override public SpineStageView.DynamicSelectorSlot dynamicSelector(String argName) { return sv.dynamicSelector(argName); }
                @Override public CommandContext<S> plainContextOrNull() { return null; }
                @Override public CommandContext<S> frozenSpineLeafContextOrNull() { return sv.frozenLeafContextOrNull(); }
                @Override public SpineStageView<S> spineStageViewOrNull() { return sv; }
            };
        }

        static <S> StageView<S> ofPlain(CommandContext<S> ctx) {
            return new StageView<>() {
                @Override public List<ParsedCommandNode<S>> nodes() { return ctx.getNodes(); }
                @Override public String rawInput() { return ctx.getInput(); }
                @Override public boolean isTemplate() { return false; }
                @Override public boolean isStaticArg(String argName) { return safeGetPlainArg(ctx, argName) != null; }
                @Override public Object staticArgValue(String argName) { return safeGetPlainArg(ctx, argName); }
                @Override public SpineHoleSpec dynamicHole(String argName) { return null; }
                @Override public CommandContext<S> plainContextOrNull() { return ctx; }
            };
        }
    }

    private record LiftCtx<S>(
            McArgUnpacker unpacker,
            LiftOptions opts,
            Map<String, MacroParamSchema.MacroParamType> paramTypes,
            boolean isTemplate,
            Object originalUnboundAction,
            Object topChainOrTemplate,
            String rawCommand,
            int line,
            boolean[] paramTypeConflict,
            Set<Integer> blueprintPromotedHoles,
            Map<String, String> canonicalHoles
    ) {}

    @FunctionalInterface
    private interface FrameWrapper {
        Region wrap(Region body);
    }

    // ---- Stage Sequence Lifting (Handles execute, return run, and leaf commands) ----

    private <S> List<IrOp> liftStageSequence(
            List<StageView<S>> stages,
            int startIdx,
            boolean insideExecute,
            boolean selfNonPlayer,
            LiftCtx<S> ctx
    ) {
        return liftStageSequence(stages, startIdx, insideExecute, selfNonPlayer, false, ctx);
    }

    private <S> List<IrOp> liftStageSequence(
            List<StageView<S>> stages,
            int startIdx,
            boolean insideExecute,
            boolean selfNonPlayer,
            boolean insideCaptureResult,
            LiftCtx<S> ctx
    ) {
        if (startIdx >= stages.size()) {
            return List.of();
        }
        StageView<S> first = stages.get(startIdx);
        List<ParsedCommandNode<S>> nodes = first.nodes();
        if (nodes.isEmpty() || !(nodes.get(0).getNode() instanceof LiteralCommandNode<S> headLit)) {
            return null;
        }
        String head = headLit.getLiteral();

        // 1. `execute ...` chain (or redirected continuation stage inside `execute`)
        if ("execute".equals(head) || insideExecute) {
            return liftExecuteChain(stages, startIdx, insideExecute, selfNonPlayer, insideCaptureResult, ctx);
        }

        // 2. `return run <subcommand>` (redirect modifier stage followed by inner command stages)
        if ("return".equals(head) && nodes.size() == 2 && isLiteral(nodes.get(1), "run")) {
            if (startIdx + 1 >= stages.size()) {
                return null;
            }
            List<IrOp> inner = liftStageSequence(stages, startIdx + 1, false, selfNonPlayer, true, ctx);
            if (inner == null) {
                return null;
            }
            return List.of(new IrOp.Return(null, false, true, new Region(inner), ctx.line()));
        }

        // 3. Vanilla alias redirects (e.g. `tp` -> `teleport` literal node): Stage 0 is `[Literal("tp")]`,
        //    Stage 1 holds `[targets, location, ...]` with rootNode == Literal("teleport")!
        if ("tp".equals(head) && nodes.size() == 1 && startIdx + 1 == stages.size() - 1) {
            List<IrOp> tpOps = liftTeleport(stages.get(startIdx + 1), 0, ctx);
            if (tpOps != null) {
                return tpOps;
            }
            IrOp suffixFallback = makeSpineSuffixFallback(stages, startIdx, selfNonPlayer, ctx);
            return suffixFallback != null ? List.of(suffixFallback) : null;
        }

        // 4. Single terminal leaf stage (or multi-stage spine alias/redirect suffix bridged via ParameterizedChainBlueprint)
        if (startIdx != stages.size() - 1) {
            IrOp suffixFallback = makeSpineSuffixFallback(stages, startIdx, selfNonPlayer, ctx);
            return suffixFallback != null ? List.of(suffixFallback) : null;
        }
        List<IrOp> leaf = liftLeafStage(first, head, selfNonPlayer, insideCaptureResult, ctx);
        if (leaf != null) {
            return leaf;
        }
        IrOp spineFallback = makeSpineSuffixFallback(stages, startIdx, selfNonPlayer, ctx);
        return spineFallback != null ? List.of(spineFallback) : null;
    }

    private <S> List<IrOp> liftExecuteChain(
            List<StageView<S>> stages,
            int startIdx,
            boolean alreadyInsideExecute,
            boolean selfNonPlayer,
            boolean insideCaptureResult,
            LiftCtx<S> ctx
    ) {
        List<FrameWrapper> frames = new ArrayList<>();
        boolean curSelfNonPlayer = selfNonPlayer;
        boolean curInsideCapture = insideCaptureResult;
        int sIdx = startIdx;
        List<IrOp> leafOps = null;

        while (sIdx < stages.size()) {
            StageView<S> st = stages.get(sIdx);
            List<ParsedCommandNode<S>> nodes = st.nodes();
            if (nodes.isEmpty()) return null;

            int nIdx = 0;
            if (sIdx == startIdx && !alreadyInsideExecute) {
                if (!isLiteral(nodes.get(0), "execute")) return null;
                nIdx = 1;
            }
            if (nIdx >= nodes.size()) return null;
            if (!(nodes.get(nIdx).getNode() instanceof LiteralCommandNode<S> kwNode)) return null;
            String kw = kwNode.getLiteral();

            if ("run".equals(kw)) {
                if (nIdx + 1 != nodes.size()) return null;
                if (sIdx + 1 >= stages.size()) return null;
                List<IrOp> sub = liftStageSequence(stages, sIdx + 1, false, curSelfNonPlayer, curInsideCapture, ctx);
                if (sub != null) {
                    leafOps = sub;
                } else {
                    // Leaf command is non-hot / modded -> lift all enclosing `execute` modifiers and
                    // bridge the suffix (single-stage OR multi-stage spine suffix)!
                    IrOp spineSuffix = makeSpineSuffixFallback(stages, sIdx + 1, curSelfNonPlayer, ctx);
                    if (spineSuffix != null) {
                        leafOps = List.of(spineSuffix);
                    } else if (sIdx + 1 == stages.size() - 1) {
                        IrOp leafFallback = makeLeafStageFallback(stages.get(sIdx + 1), curSelfNonPlayer, ctx);
                        if (leafFallback == null) return null;
                        leafOps = List.of(leafFallback);
                    } else {
                        return null;
                    }
                }
                sIdx = stages.size();
                break;
            }

            boolean isTerminalStage = (sIdx == stages.size() - 1);
            boolean storeSimpleLeafFollows = isSimpleNonForkingRunLeaf(stages, sIdx);
            ExecuteClauseResult clause = liftExecuteClause(st, nIdx, curSelfNonPlayer, isTerminalStage, storeSimpleLeafFollows, ctx);
            if (clause == null) {
                // For stabilized Packrat spines, bridge ONLY the unlifted execute suffix via
                // ParameterizedChainBlueprint while keeping all already-lifted prefix frames as native IR!
                IrOp spineSuffix = makeSpineSuffixFallback(stages, sIdx, curSelfNonPlayer, ctx);
                if (spineSuffix != null) {
                    leafOps = List.of(spineSuffix);
                    sIdx = stages.size();
                    break;
                }
                // Fail-closed on the ENTIRE execute chain so NO modifier is ever silently dropped!
                return null;
            }
            frames.add(clause.wrapper());
            curSelfNonPlayer = clause.nextSelfNonPlayer();
            if ("store".equals(kw)) {
                curInsideCapture = true;
            }
            sIdx++;
        }

        Region current = leafOps == null ? Region.EMPTY : new Region(leafOps);
        for (int f = frames.size() - 1; f >= 0; f--) {
            current = frames.get(f).wrap(current);
        }
        return current.ops();
    }

    private record ExecuteClauseResult(FrameWrapper wrapper, boolean nextSelfNonPlayer) {}

    private <S> ExecuteClauseResult liftExecuteClause(
            StageView<S> st,
            int nIdx,
            boolean curSelfNonPlayer,
            boolean isTerminalStage,
            boolean storeSimpleLeafFollows,
            LiftCtx<S> ctx
    ) {
        List<ParsedCommandNode<S>> nodes = st.nodes();
        String kw = literalAt(nodes, nIdx);
        if (kw == null) return null;
        int line = ctx.line();

        return switch (kw) {
            case "as" -> {
                if (nodes.size() != nIdx + 2) yield null;
                SelectorPlan sel = unpackStaticSelector(st, nodes.get(nIdx + 1), ctx);
                if (sel != null) {
                    boolean nextNonPlayer = isSelectorGuaranteedNonPlayer(sel);
                    int elemLocal = localSeq.getAndIncrement();
                    FrameWrapper w = body -> {
                        List<IrOp> inner = new ArrayList<>(body.ops().size() + 1);
                        inner.add(new IrOp.WriteState(StateLoc.CTX_EXECUTOR,
                                new Expr.Load(new StateLoc.Local(elemLocal, ValueType.ENTITY), ValueType.ENTITY),
                                false, line));
                        inner.addAll(body.ops());
                        return Region.of(new IrOp.ForEachEntity(sel, null, elemLocal, new Region(inner), line));
                    };
                    yield new ExecuteClauseResult(w, nextNonPlayer);
                }
                SpineStageView.DynamicSelectorSlot dynSel = dynamicSelectorOf(st, nodes.get(nIdx + 1));
                if (dynSel != null) {
                    boolean nextNonPlayer = dynSel.hints().isGuaranteedNonPlayer();
                    // 1. Sound IR Filter Pushdown: `!hasLimit && sort != random && !hasPredicateOrColdOption`
                    if (dynSel.canPushdownAllDynamicClauses()) {
                        int elemLocal = localSeq.getAndIncrement();
                        Expr elemLoad = new Expr.Load(new StateLoc.Local(elemLocal, ValueType.ENTITY), ValueType.ENTITY);
                        Expr pushedFilter = buildPushedDownFilterExpr(dynSel, elemLoad, ctx);
                        if (pushedFilter != null) {
                            FrameWrapper w = body -> {
                                List<IrOp> inner = new ArrayList<>(body.ops().size() + 1);
                                inner.add(new IrOp.WriteState(StateLoc.CTX_EXECUTOR, elemLoad, false, line));
                                inner.addAll(body.ops());
                                Region filtered = Region.of(new IrOp.If(
                                        pushedFilter, new Region(inner), Region.EMPTY, false, line));
                                return Region.of(new IrOp.ForEachEntity(
                                        dynSel.staticBasePlan(), null, elemLocal, filtered, line));
                            };
                            yield new ExecuteClauseResult(w, nextNonPlayer);
                        }
                    }
                    // 2. Non-pushdown single-entity dynamic selector (e.g. `limit=1`, `@p`, `@r`, `@n`):
                    //    never push down across limit/random/nearest; resolve single Entity SSA local directly!
                    if (dynSel.hints().isGuaranteedSingle()) {
                        Expr specExpr = buildDynamicSelectorSpecExpr(dynSel, ctx);
                        if (specExpr != null) {
                            int elemLocal = localSeq.getAndIncrement();
                            Expr elemLoad = new Expr.Load(new StateLoc.Local(elemLocal, ValueType.ENTITY), ValueType.ENTITY);
                            FrameWrapper w = body -> {
                                IrOp resolve = new IrOp.Intrinsic(OpRegistry.ENTITY_RESOLVE_DYN,
                                        List.of(specExpr), elemLocal, line);
                                Expr notNull = new Expr.Unary(Expr.UnaryOp.NOT_NULL, elemLoad, ValueType.BOOL);
                                List<IrOp> inner = new ArrayList<>(body.ops().size() + 1);
                                inner.add(new IrOp.WriteState(StateLoc.CTX_EXECUTOR, elemLoad, false, line));
                                inner.addAll(body.ops());
                                return Region.of(resolve, new IrOp.If(notNull, new Region(inner), Region.EMPTY, false, line));
                            };
                            yield new ExecuteClauseResult(w, nextNonPlayer);
                        }
                    }
                }
                yield null;
            }
            case "at" -> {
                if (nodes.size() != nIdx + 2) yield null;
                SelectorPlan sel = unpackStaticSelector(st, nodes.get(nIdx + 1), ctx);
                if (sel != null) {
                    FrameWrapper w = buildAtWrapper(sel, line);
                    yield new ExecuteClauseResult(w, curSelfNonPlayer);
                }
                SpineStageView.DynamicSelectorSlot dynSel = dynamicSelectorOf(st, nodes.get(nIdx + 1));
                if (dynSel != null) {
                    if (dynSel.canPushdownAllDynamicClauses()) {
                        int elemLocal = localSeq.getAndIncrement();
                        EntityRef eRef = new EntityRef.EntityLocal(elemLocal, false);
                        Expr elemLoad = new Expr.Load(new StateLoc.Local(elemLocal, ValueType.ENTITY), ValueType.ENTITY);
                        Expr pushedFilter = buildPushedDownFilterExpr(dynSel, elemLoad, ctx);
                        if (pushedFilter != null) {
                            Expr entLvl = new Expr.Query(OpRegistry.ENTITY_LEVEL, List.of(elemLoad));
                            FrameWrapper w = body -> {
                                Region atBody = wrapCtxWrites(
                                        List.of(StateLoc.CTX_X, StateLoc.CTX_Y, StateLoc.CTX_Z,
                                                StateLoc.CTX_YAW, StateLoc.CTX_PITCH, StateLoc.CTX_DIM),
                                        List.of(
                                                new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.POS_X), ValueType.DOUBLE),
                                                new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.POS_Y), ValueType.DOUBLE),
                                                new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.POS_Z), ValueType.DOUBLE),
                                                new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.ROT_YAW), ValueType.FLOAT),
                                                new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.ROT_PITCH), ValueType.FLOAT),
                                                entLvl
                                        ), body, line);
                                Region filtered = Region.of(new IrOp.If(
                                        pushedFilter, atBody, Region.EMPTY, false, line));
                                return Region.of(new IrOp.ForEachEntity(
                                        dynSel.staticBasePlan(), null, elemLocal, filtered, line));
                            };
                            yield new ExecuteClauseResult(w, curSelfNonPlayer);
                        }
                    }
                    if (dynSel.hints().isGuaranteedSingle()) {
                        Expr specExpr = buildDynamicSelectorSpecExpr(dynSel, ctx);
                        if (specExpr != null) {
                            int elemLocal = localSeq.getAndIncrement();
                            EntityRef eRef = new EntityRef.EntityLocal(elemLocal, false);
                            Expr elemLoad = new Expr.Load(new StateLoc.Local(elemLocal, ValueType.ENTITY), ValueType.ENTITY);
                            Expr entLvl = new Expr.Query(OpRegistry.ENTITY_LEVEL, List.of(elemLoad));
                            FrameWrapper w = body -> {
                                IrOp resolve = new IrOp.Intrinsic(OpRegistry.ENTITY_RESOLVE_DYN,
                                        List.of(specExpr), elemLocal, line);
                                Expr notNull = new Expr.Unary(Expr.UnaryOp.NOT_NULL, elemLoad, ValueType.BOOL);
                                Region guarded = wrapCtxWrites(
                                        List.of(StateLoc.CTX_X, StateLoc.CTX_Y, StateLoc.CTX_Z,
                                                StateLoc.CTX_YAW, StateLoc.CTX_PITCH, StateLoc.CTX_DIM),
                                        List.of(
                                                new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.POS_X), ValueType.DOUBLE),
                                                new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.POS_Y), ValueType.DOUBLE),
                                                new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.POS_Z), ValueType.DOUBLE),
                                                new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.ROT_YAW), ValueType.FLOAT),
                                                new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.ROT_PITCH), ValueType.FLOAT),
                                                entLvl
                                        ), body, line);
                                return Region.of(resolve, new IrOp.If(notNull, guarded, Region.EMPTY, false, line));
                            };
                            yield new ExecuteClauseResult(w, curSelfNonPlayer);
                        }
                    }
                }
                yield null;
            }
            case "on" -> {
                if (nodes.size() != nIdx + 2) yield null;
                String relLit = literalAt(nodes, nIdx + 1);
                if (relLit == null) yield null;
                EntityRelation rel;
                try {
                    rel = EntityRelation.parse(relLit);
                } catch (IllegalArgumentException ex) {
                    yield null;
                }
                int elemLocal = localSeq.getAndIncrement();
                FrameWrapper w = body -> {
                    List<IrOp> inner = new ArrayList<>(body.ops().size() + 1);
                    inner.add(new IrOp.WriteState(StateLoc.CTX_EXECUTOR,
                            new Expr.Load(new StateLoc.Local(elemLocal, ValueType.ENTITY), ValueType.ENTITY),
                            false, line));
                    inner.addAll(body.ops());
                    return Region.of(new IrOp.ForEachEntity(SelectorPlan.SELF, rel, elemLocal, new Region(inner), line));
                };
                yield new ExecuteClauseResult(w, false);
            }
            case "positioned" -> {
                if (nodes.size() == nIdx + 3 && isLiteral(nodes.get(nIdx + 1), "as")) {
                    SelectorPlan sel = unpackStaticSelector(st, nodes.get(nIdx + 2), ctx);
                    if (sel == null) yield null;
                    yield new ExecuteClauseResult(buildPositionedAsWrapper(sel, line), curSelfNonPlayer);
                }
                if (nodes.size() == nIdx + 3 && isLiteral(nodes.get(nIdx + 1), "over")) {
                    int hmOrd = unpackHeightmap(st, nodes.get(nIdx + 2), ctx);
                    if (hmOrd < 0) yield null;
                    FrameWrapper w = body -> {
                        Expr cx = new Expr.Load(StateLoc.CTX_X, ValueType.DOUBLE);
                        Expr cz = new Expr.Load(StateLoc.CTX_Z, ValueType.DOUBLE);
                        Expr loaded = new Expr.Query(OpRegistry.HAS_CHUNK, List.of(cx, cz));
                        Expr newY = new Expr.Query(OpRegistry.HEIGHTMAP_Y, List.of(Expr.Const.ofInt(hmOrd), cx, cz));
                        Region moved = wrapCtxWrites(List.of(StateLoc.CTX_Y), List.of(newY), body, line);
                        return Region.of(new IrOp.If(loaded, moved, Region.EMPTY, false, line));
                    };
                    yield new ExecuteClauseResult(w, curSelfNonPlayer);
                }
                if (nodes.size() == nIdx + 2) {
                    CoordExpr coord = liftCoordArg(st, nodes.get(nIdx + 1), ctx);
                    if (coord == null) yield null;
                    Expr[] xyz = coordToExprs(coord);
                    // Vanilla ExecuteCommand: `positioned <pos>` resets anchor to FEET after evaluating <pos>
                    // against the prior anchor (unlike `positioned as` / `positioned over`, which preserve anchor).
                    FrameWrapper w = body -> wrapCtxWrites(
                            List.of(StateLoc.CTX_X, StateLoc.CTX_Y, StateLoc.CTX_Z, StateLoc.CTX_ANCHOR),
                            List.of(xyz[0], xyz[1], xyz[2], Expr.Const.ofInt(AnchorKind.FEET.flagBit())), body, line);
                    yield new ExecuteClauseResult(w, curSelfNonPlayer);
                }
                yield null;
            }
            case "rotated" -> {
                if (nodes.size() == nIdx + 3 && isLiteral(nodes.get(nIdx + 1), "as")) {
                    SelectorPlan sel = unpackStaticSelector(st, nodes.get(nIdx + 2), ctx);
                    if (sel == null) yield null;
                    yield new ExecuteClauseResult(buildRotatedAsWrapper(sel, line), curSelfNonPlayer);
                }
                if (nodes.size() == nIdx + 2) {
                    RotExpr rot = liftRotArg(st, nodes.get(nIdx + 1), ctx);
                    if (rot == null) yield null;
                    Expr[] yp = rotToExprs(rot);
                    FrameWrapper w = body -> wrapCtxWrites(
                            List.of(StateLoc.CTX_YAW, StateLoc.CTX_PITCH),
                            List.of(yp[0], yp[1]), body, line);
                    yield new ExecuteClauseResult(w, curSelfNonPlayer);
                }
                yield null;
            }
            case "facing" -> {
                if (nodes.size() == nIdx + 4 && isLiteral(nodes.get(nIdx + 1), "entity")) {
                    SelectorPlan sel = unpackStaticSelector(st, nodes.get(nIdx + 2), ctx);
                    AnchorKind anchor = unpackAnchor(st, nodes.get(nIdx + 3), ctx);
                    if (sel == null || anchor == null) yield null;
                    yield new ExecuteClauseResult(buildFacingEntityWrapper(sel, anchor.flagBit(), line), curSelfNonPlayer);
                }
                if (nodes.size() == nIdx + 2) {
                    CoordExpr coord = liftCoordArg(st, nodes.get(nIdx + 1), ctx);
                    if (coord == null) yield null;
                    yield new ExecuteClauseResult(buildFacingPosWrapper(coord, line), curSelfNonPlayer);
                }
                yield null;
            }
            case "align" -> {
                if (nodes.size() != nIdx + 2) yield null;
                int mask = unpackSwizzle(st, nodes.get(nIdx + 1), ctx);
                if (mask <= 0) yield null;
                List<StateLoc> slots = new ArrayList<>(3);
                List<Expr> vals = new ArrayList<>(3);
                if ((mask & StateLoc.ALIGN_X) != 0) {
                    slots.add(StateLoc.CTX_X);
                    vals.add(new Expr.Unary(Expr.UnaryOp.FLOOR, new Expr.Load(StateLoc.CTX_X, ValueType.DOUBLE), ValueType.DOUBLE));
                }
                if ((mask & StateLoc.ALIGN_Y) != 0) {
                    slots.add(StateLoc.CTX_Y);
                    vals.add(new Expr.Unary(Expr.UnaryOp.FLOOR, new Expr.Load(StateLoc.CTX_Y, ValueType.DOUBLE), ValueType.DOUBLE));
                }
                if ((mask & StateLoc.ALIGN_Z) != 0) {
                    slots.add(StateLoc.CTX_Z);
                    vals.add(new Expr.Unary(Expr.UnaryOp.FLOOR, new Expr.Load(StateLoc.CTX_Z, ValueType.DOUBLE), ValueType.DOUBLE));
                }
                FrameWrapper w = body -> wrapCtxWrites(slots, vals, body, line);
                yield new ExecuteClauseResult(w, curSelfNonPlayer);
            }
            case "anchored" -> {
                if (nodes.size() != nIdx + 2) yield null;
                AnchorKind kind = unpackAnchor(st, nodes.get(nIdx + 1), ctx);
                if (kind == null) yield null;
                FrameWrapper w = body -> wrapCtxWrites(
                        List.of(StateLoc.CTX_ANCHOR),
                        List.of(Expr.Const.ofInt(kind.flagBit())), body, line);
                yield new ExecuteClauseResult(w, curSelfNonPlayer);
            }
            case "in" -> {
                if (nodes.size() != nIdx + 2) yield null;
                ResourceId dim = unpackStaticResourceId(st, nodes.get(nIdx + 1), ctx);
                Expr resolveQuery;
                if (dim != null) {
                    resolveQuery = new Expr.Query(OpRegistry.RESOLVE_LEVEL, List.of(Expr.Const.ofString(dim.toString())));
                } else {
                    Expr dimObj = liftResourceIdObjArg(st, nodes.get(nIdx + 1), false, ctx);
                    if (dimObj == null) yield null;
                    resolveQuery = new Expr.Query(OpRegistry.RESOLVE_LEVEL_DYN, List.of(dimObj));
                }
                int levelLocal = localSeq.getAndIncrement();
                int scaleLocal = localSeq.getAndIncrement();
                FrameWrapper w = body -> {
                    StateLoc.Local lvlLoc = new StateLoc.Local(levelLocal, ValueType.LEVEL);
                    StateLoc.Local scaleLoc = new StateLoc.Local(scaleLocal, ValueType.DOUBLE);
                    Expr lvlLoad = new Expr.Load(lvlLoc, ValueType.LEVEL);
                    Expr scaleLoad = new Expr.Load(scaleLoc, ValueType.DOUBLE);
                    IrOp resolveLvl = new IrOp.WriteState(lvlLoc, resolveQuery, false, line);
                    Expr scaleExpr = new Expr.Query(OpRegistry.DIM_COORD_SCALE,
                            List.of(new Expr.Load(StateLoc.CTX_DIM, ValueType.LEVEL), lvlLoad));
                    IrOp computeScale = new IrOp.WriteState(scaleLoc, scaleExpr, false, line);
                    Region wrapped = wrapCtxWrites(
                            List.of(StateLoc.CTX_DIM, StateLoc.CTX_X, StateLoc.CTX_Z),
                            List.of(
                                    lvlLoad,
                                    Expr.mul(new Expr.Load(StateLoc.CTX_X, ValueType.DOUBLE), scaleLoad, ValueType.DOUBLE),
                                    Expr.mul(new Expr.Load(StateLoc.CTX_Z, ValueType.DOUBLE), scaleLoad, ValueType.DOUBLE)
                            ), body, line);
                    List<IrOp> guarded = new ArrayList<>(1 + wrapped.ops().size());
                    guarded.add(computeScale);
                    guarded.addAll(wrapped.ops());
                    Expr notNull = new Expr.Unary(Expr.UnaryOp.NOT_NULL, lvlLoad, ValueType.BOOL);
                    return Region.of(resolveLvl, new IrOp.If(notNull, new Region(guarded), Region.EMPTY, false, line));
                };
                yield new ExecuteClauseResult(w, curSelfNonPlayer);
            }
            case "summon" -> {
                if (nodes.size() != nIdx + 2) yield null;
                ResourceId typeId = unpackStaticResourceId(st, nodes.get(nIdx + 1), ctx);
                if (typeId == null) yield null;
                boolean nextNonPlayer = !"minecraft:player".equals(typeId.toString());
                int savedExec = localSeq.getAndIncrement();
                int spawned = localSeq.getAndIncrement();
                FrameWrapper w = body -> {
                    List<IrOp> inner = new ArrayList<>(body.ops().size() + 3);
                    inner.add(IrOp.readState(StateLoc.CTX_EXECUTOR, savedExec, ValueType.ENTITY, line));
                    inner.add(new IrOp.WriteState(StateLoc.CTX_EXECUTOR,
                            new Expr.Load(new StateLoc.Local(spawned, ValueType.ENTITY), ValueType.ENTITY),
                            false, line));
                    inner.addAll(body.ops());
                    inner.add(new IrOp.WriteState(StateLoc.CTX_EXECUTOR,
                            new Expr.Load(new StateLoc.Local(savedExec, ValueType.ENTITY), ValueType.ENTITY),
                            false, line));
                    IrOp summon = new IrOp.Intrinsic(OpRegistry.SUMMON_ENTITY,
                            List.of(Expr.Const.ofObj(typeId)), spawned, line);
                    Expr notNull = new Expr.Unary(Expr.UnaryOp.NOT_NULL,
                            new Expr.Load(new StateLoc.Local(spawned, ValueType.ENTITY), ValueType.ENTITY), ValueType.BOOL);
                    return Region.of(summon, new IrOp.If(notNull, new Region(inner), Region.EMPTY, false, line));
                };
                yield new ExecuteClauseResult(w, nextNonPlayer);
            }
            case "if", "unless" -> {
                boolean negated = "unless".equals(kw);
                FrameWrapper w = liftExecuteCondition(st, nIdx + 1, negated, isTerminalStage, ctx);
                yield w == null ? null : new ExecuteClauseResult(w, curSelfNonPlayer);
            }
            case "store" -> {
                FrameWrapper w = liftExecuteStore(st, nIdx + 1, storeSimpleLeafFollows, ctx);
                yield w == null ? null : new ExecuteClauseResult(w, curSelfNonPlayer);
            }
            default -> null;
        };
    }

    private <S> FrameWrapper liftExecuteCondition(
            StageView<S> st,
            int cIdx,
            boolean negated,
            boolean isTerminal,
            LiftCtx<S> ctx
    ) {
        List<ParsedCommandNode<S>> nodes = st.nodes();
        if (cIdx >= nodes.size()) return null;
        String condKind = literalAt(nodes, cIdx);
        if (condKind == null) return null;
        int line = ctx.line();

        if ("function".equals(condKind)) {
            if (nodes.size() != cIdx + 2) return null;
            McArgUnpacker.ResourceRef ref = unpackStaticResourceOrTag(st, nodes.get(cIdx + 1), ctx);
            int predLocal = localSeq.getAndIncrement();
            if (ref != null) {
                Callee callee = ref.isTag() ? new Callee.Tag(ref.id()) : new Callee.Direct(ref.id());
                return body -> {
                    IrOp callPred = new IrOp.Intrinsic(OpRegistry.CALL_FUNCTION_PRED,
                            List.of(Expr.Const.ofObj(callee)), predLocal, line);
                    Expr resExpr = new Expr.Load(new StateLoc.Local(predLocal, ValueType.BOOL), ValueType.BOOL);
                    Expr condExpr = negated ? Expr.not(resExpr) : resExpr;
                    return Region.of(callPred, new IrOp.If(condExpr, body, Region.EMPTY, true, line));
                };
            }
            Expr dynTarget = liftResourceIdObjArg(st, nodes.get(cIdx + 1), true, ctx);
            if (dynTarget == null) return null;
            Expr resolvedFn = new Expr.Query(OpRegistry.FN_RESOLVE, List.of(dynTarget));
            return body -> {
                IrOp callPred = new IrOp.Intrinsic(OpRegistry.QUERY_CALL_FUNCTION_DYN,
                        List.of(resolvedFn), predLocal, line);
                Expr resExpr = new Expr.Load(new StateLoc.Local(predLocal, ValueType.BOOL), ValueType.BOOL);
                Expr condExpr = negated ? Expr.not(resExpr) : resExpr;
                return Region.of(callPred, new IrOp.If(condExpr, body, Region.EMPTY, true, line));
            };
        }

        Expr cond;
        boolean triStateInt = false;
        boolean blocksTriState = false;
        Expr loadedGuard = null;

        switch (condKind) {
            case "score" -> {
                if (nodes.size() == cIdx + 5 && isLiteral(nodes.get(cIdx + 3), "matches")) {
                    ScoreHolder lh = unpackStaticScoreHolder(st, nodes.get(cIdx + 1), ctx);
                    String lo = unpackStaticString(st, nodes.get(cIdx + 2));
                    ScoreRange range = unpackStaticIntRange(st, nodes.get(cIdx + 4), ctx);
                    if (lh instanceof ScoreHolder.Named ln && ln.isWildcard()) {
                        return null;
                    }
                    if (lh != null && lo != null && range != null) {
                        if (negated
                                || (lh instanceof ScoreHolder.Selected sel
                                        && sel.selector().sort() == SelectorPlan.SelectorSort.RANDOM)) {
                            cond = new Expr.Query(OpRegistry.SCORE_MATCHES_CHECK,
                                    List.of(Expr.Const.ofObj(lh), Expr.Const.ofString(lo), Expr.Const.ofObj(range)));
                            triStateInt = true;
                        } else {
                            cond = Expr.scoreMatches(makeSlot(lh, lo, ctx), range);
                        }
                    } else {
                        Expr lhExpr = liftScoreHolderHandleArg(st, nodes.get(cIdx + 1), ctx);
                        Expr loExpr = liftObjectiveHandleArg(st, nodes.get(cIdx + 2), ctx);
                        Expr rangeExpr = liftScoreRangeObjArg(st, nodes.get(cIdx + 4), ctx);
                        if (lhExpr == null || loExpr == null || rangeExpr == null) {
                            return null;
                        }
                        cond = new Expr.Query(OpRegistry.QUERY_SCORE_MATCHES_DYN,
                                List.of(lhExpr, loExpr, rangeExpr));
                        triStateInt = true;
                    }
                } else if (nodes.size() == cIdx + 6) {
                    ScoreHolder lh = unpackStaticScoreHolder(st, nodes.get(cIdx + 1), ctx);
                    String lo = unpackStaticString(st, nodes.get(cIdx + 2));
                    String opLit = literalAt(nodes, cIdx + 3);
                    ScoreHolder rh = unpackStaticScoreHolder(st, nodes.get(cIdx + 4), ctx);
                    String ro = unpackStaticString(st, nodes.get(cIdx + 5));
                    if (opLit == null
                            || (lh instanceof ScoreHolder.Named ln && ln.isWildcard())
                            || (rh instanceof ScoreHolder.Named rn && rn.isWildcard())) {
                        return null;
                    }
                    CompareOp cmp;
                    try {
                        cmp = CompareOp.parse(opLit);
                    } catch (IllegalArgumentException ex) {
                        return null;
                    }
                    if (lh != null && lo != null && rh != null && ro != null) {
                        boolean lSel = lh instanceof ScoreHolder.Selected;
                        boolean rSel = rh instanceof ScoreHolder.Selected;
                        boolean anyRandom = (lSel && ((ScoreHolder.Selected) lh).selector().sort() == SelectorPlan.SelectorSort.RANDOM)
                                || (rSel && ((ScoreHolder.Selected) rh).selector().sort() == SelectorPlan.SelectorSort.RANDOM);
                        if (negated || anyRandom) {
                            cond = new Expr.Query(OpRegistry.SCORE_COMPARE_CHECK,
                                    List.of(Expr.Const.ofObj(lh), Expr.Const.ofString(lo),
                                            Expr.Const.ofInt(cmp.ordinal()),
                                            Expr.Const.ofObj(rh), Expr.Const.ofString(ro)));
                            triStateInt = true;
                        } else {
                            StateLoc.Score lLoc = new StateLoc.Score(makeSlot(lh, lo, ctx));
                            StateLoc.Score rLoc = new StateLoc.Score(makeSlot(rh, ro, ctx));
                            cond = Expr.and(
                                    new Expr.HasState(lLoc),
                                    Expr.and(
                                            new Expr.HasState(rLoc),
                                            new Expr.Binary(Expr.BinaryOp.fromCompareOp(cmp),
                                                    new Expr.Load(lLoc, ValueType.INT),
                                                    new Expr.Load(rLoc, ValueType.INT),
                                                    ValueType.BOOL)));
                        }
                    } else {
                        Expr lhExpr = liftScoreHolderHandleArg(st, nodes.get(cIdx + 1), ctx);
                        Expr loExpr = liftObjectiveHandleArg(st, nodes.get(cIdx + 2), ctx);
                        Expr rhExpr = liftScoreHolderHandleArg(st, nodes.get(cIdx + 4), ctx);
                        Expr roExpr = liftObjectiveHandleArg(st, nodes.get(cIdx + 5), ctx);
                        if (lhExpr == null || loExpr == null || rhExpr == null || roExpr == null) {
                            return null;
                        }
                        cond = new Expr.Query(OpRegistry.QUERY_SCORE_COMPARE_DYN,
                                List.of(lhExpr, loExpr, Expr.Const.ofInt(cmp.ordinal()), rhExpr, roExpr));
                        triStateInt = true;
                    }
                } else {
                    return null;
                }
            }
            case "entity" -> {
                if (nodes.size() != cIdx + 2) return null;
                SelectorPlan sel = unpackStaticSelector(st, nodes.get(cIdx + 1), ctx);
                if (sel != null) {
                    cond = new Expr.Query(OpRegistry.ENTITY_COUNT, List.of(Expr.Const.ofObj(sel)));
                } else {
                    Expr dynSelObj = liftEntityTargetObjArg(st, nodes.get(cIdx + 1), ctx);
                    if (dynSelObj == null) return null;
                    cond = (isTerminal && !negated)
                            ? new Expr.Query(OpRegistry.SELECTOR_COUNT_DYN, List.of(dynSelObj))
                            : new Expr.Query(OpRegistry.SELECTOR_HAS_ANY_DYN, List.of(dynSelObj));
                }
            }
            case "block" -> {
                if (nodes.size() != cIdx + 3) return null;
                CoordExpr pos = liftCoordArg(st, nodes.get(cIdx + 1), ctx);
                if (pos == null) return null;
                Expr[] xyz = coordToExprs(pos);
                ParsedCommandNode<S> blkNode = nodes.get(cIdx + 2);
                BlockMatcher bm = unpackStaticBlockMatcher(st, blkNode, ctx);
                if (bm != null) {
                    cond = new Expr.Query(OpRegistry.BLOCK_MATCHES,
                            List.of(xyz[0], xyz[1], xyz[2], Expr.Const.ofObj(bm)));
                    if (negated) {
                        loadedGuard = new Expr.Query(OpRegistry.POS_LOADED_IN_BOUNDS, List.of(xyz[0], xyz[1], xyz[2]));
                    }
                } else {
                    Object rawPred = staticArgValue(st, blkNode);
                    if (rawPred != null && ctx.unpacker().isBlockPredicate(rawPred)) {
                        cond = new Expr.Query(OpRegistry.BLOCK_PREDICATE_EVAL,
                                List.of(xyz[0], xyz[1], xyz[2], Expr.Const.ofObj(rawPred)));
                        triStateInt = true;
                    } else {
                        String macroVar = pureMacroVarName(st, blkNode);
                        if (macroVar == null) return null;
                        recordParamType(ctx, macroVar, MacroParamSchema.MacroParamType.STRING);
                        cond = new Expr.Query(OpRegistry.BLOCK_MATCHES_DYNAMIC,
                                List.of(xyz[0], xyz[1], xyz[2], new Expr.MacroArg(macroVar, ValueType.STRING)));
                        if (negated) {
                            loadedGuard = new Expr.Query(OpRegistry.POS_LOADED_IN_BOUNDS, List.of(xyz[0], xyz[1], xyz[2]));
                        }
                    }
                }
            }
            case "blocks" -> {
                if (nodes.size() != cIdx + 5) return null;
                CoordExpr start = liftCoordArg(st, nodes.get(cIdx + 1), ctx);
                CoordExpr end = liftCoordArg(st, nodes.get(cIdx + 2), ctx);
                CoordExpr dest = liftCoordArg(st, nodes.get(cIdx + 3), ctx);
                String scanMode = literalAt(nodes, cIdx + 4);
                if (start == null || end == null || dest == null
                        || (!"all".equals(scanMode) && !"masked".equals(scanMode))) {
                    return null;
                }
                Expr[] s = coordToExprs(start);
                Expr[] e = coordToExprs(end);
                Expr[] d = coordToExprs(dest);
                cond = new Expr.Query(OpRegistry.BLOCKS_MATCH, List.of(
                        s[0], s[1], s[2], e[0], e[1], e[2], d[0], d[1], d[2],
                        Expr.Const.ofBool("masked".equals(scanMode))));
                blocksTriState = true;
            }
            case "data" -> {
                if (nodes.size() != cIdx + 4) return null;
                String kind = literalAt(nodes, cIdx + 1);
                if (kind == null) return null;
                switch (kind) {
                    case "storage" -> {
                        ResourceId staticNs = unpackStaticResourceId(st, nodes.get(cIdx + 2), ctx);
                        CompiledPath staticPath = liftNbtPathArg(st, nodes.get(cIdx + 3), ctx);
                        if (staticNs != null && staticPath != null) {
                            cond = (isTerminal && !negated)
                                    ? new Expr.Query(OpRegistry.STORAGE_DATA_COUNT,
                                            List.of(Expr.Const.ofObj(staticNs), Expr.Const.ofObj(staticPath)))
                                    : new Expr.HasState(new StateLoc.Storage(staticNs, staticPath));
                        } else {
                            Expr nsObj = liftResourceIdObjArg(st, nodes.get(cIdx + 2), false, ctx);
                            LiftedNbtPath dynPath = liftDynamicNbtPath(st, nodes.get(cIdx + 3), ctx);
                            if (nsObj == null || dynPath == null) return null;
                            if (dynPath.isSimpleKeyIndexChain()) {
                                Expr root = new Expr.Query(OpRegistry.NBT_STORAGE_ROOT, List.of(nsObj));
                                Expr leaf = buildSimpleNavExpr(root, dynPath, ctx);
                                cond = new Expr.Query(OpRegistry.NBT_TAG_EXISTS, List.of(leaf));
                            } else {
                                Expr pathObj = buildDynamicPathObjExpr(dynPath, ctx);
                                if (pathObj == null) return null;
                                cond = new Expr.Query(OpRegistry.NBT_APPLY_PATH_EXISTS,
                                        List.of(Expr.Const.ofInt(0), nsObj, pathObj));
                            }
                        }
                    }
                    case "entity" -> {
                        EntityRef staticRef = liftEntityRefArg(st, nodes.get(cIdx + 2), ctx);
                        CompiledPath staticPath = liftNbtPathArg(st, nodes.get(cIdx + 3), ctx);
                        if (staticRef != null && staticPath != null) {
                            if (isTerminal || negated) {
                                cond = new Expr.Query(OpRegistry.ENTITY_DATA_COUNT,
                                        List.of(Expr.Const.ofObj(staticRef), Expr.Const.ofObj(staticPath)));
                                triStateInt = true;
                            } else {
                                cond = new Expr.HasState(new StateLoc.EntityPath(staticRef, staticPath));
                            }
                        } else {
                            Expr targetObj = liftEntityTargetObjArg(st, nodes.get(cIdx + 2), ctx);
                            LiftedNbtPath dynPath = liftDynamicNbtPath(st, nodes.get(cIdx + 3), ctx);
                            if (targetObj == null || dynPath == null) return null;
                            Expr pathObj = buildDynamicPathObjExpr(dynPath, ctx);
                            if (pathObj == null) return null;
                            cond = new Expr.Query(OpRegistry.NBT_APPLY_PATH_EXISTS,
                                    List.of(Expr.Const.ofInt(1), targetObj, pathObj));
                            triStateInt = true;
                        }
                    }
                    case "block" -> {
                        CoordExpr pos = liftCoordArg(st, nodes.get(cIdx + 2), ctx);
                        if (pos == null) return null;
                        Expr[] xyz = coordToExprs(pos);
                        CompiledPath staticPath = unpackStaticNbtPath(st, nodes.get(cIdx + 3), ctx);
                        if (staticPath != null) {
                            cond = new Expr.Query(OpRegistry.BLOCK_DATA_EXISTS,
                                    List.of(xyz[0], xyz[1], xyz[2], Expr.Const.ofObj(staticPath)));
                            triStateInt = true;
                        } else {
                            LiftedNbtPath dynPath = liftDynamicNbtPath(st, nodes.get(cIdx + 3), ctx);
                            if (dynPath == null) return null;
                            Expr pathObj = buildDynamicPathObjExpr(dynPath, ctx);
                            if (pathObj == null) return null;
                            cond = new Expr.Query(OpRegistry.NBT_APPLY_PATH_EXISTS,
                                    List.of(Expr.Const.ofInt(2), new Expr.Vec3(xyz[0], xyz[1], xyz[2]), pathObj));
                            triStateInt = true;
                        }
                    }
                    default -> { return null; }
                }
            }
            case "predicate" -> {
                if (nodes.size() != cIdx + 2) return null;
                Object argVal = staticArgValue(st, nodes.get(cIdx + 1));
                if (argVal == null) return null;
                McArgUnpacker.PredicatePayload payload = ctx.unpacker().unpackPredicateToJson(argVal);
                if (payload == null) return null;
                JsonPredicateLowerer.Options pOpts = new JsonPredicateLowerer.Options(
                        ctx.opts().predicateResolver(),
                        ctx.opts().objectiveKinds(),
                        PredicateLowerer.ContextMode.COMMAND,
                        ctx.unpacker()::decodeResidualPredicate
                );
                if (payload.encodedJson() != null) {
                    cond = ctx.opts().predicateLowerer().lower(
                            payload.encodedJson(), payload.originalCondition(), payload.namedId(), pOpts).expr();
                } else if (payload.namedId() != null) {
                    cond = ctx.opts().predicateResolver() != null
                            ? ctx.opts().predicateLowerer().lowerNamed(payload.namedId(), pOpts).expr()
                            : new Expr.Query(OpRegistry.PREDICATE_EVAL, List.of(Expr.Const.ofObj(payload.namedId())));
                } else if (payload.originalCondition() != null) {
                    cond = new Expr.Query(FrontendOps.PRED_RESIDUAL_COND,
                            List.of(Expr.Const.ofObj(payload.originalCondition())));
                } else {
                    return null;
                }
            }
            case "loaded" -> {
                if (nodes.size() != cIdx + 2) return null;
                CoordExpr pos = liftCoordArg(st, nodes.get(cIdx + 1), ctx);
                if (pos == null) return null;
                Expr[] xyz = coordToExprs(pos);
                cond = new Expr.Query(OpRegistry.CHUNK_LOADED, List.of(xyz[0], xyz[1], xyz[2]));
            }
            case "dimension" -> {
                if (nodes.size() != cIdx + 2) return null;
                ResourceId dim = unpackStaticResourceId(st, nodes.get(cIdx + 1), ctx);
                if (dim != null) {
                    cond = new Expr.Query(OpRegistry.LEVEL_MATCHES_DIM,
                            List.of(new Expr.Load(StateLoc.CTX_DIM, ValueType.LEVEL), Expr.Const.ofString(dim.toString())));
                } else {
                    Expr dimObj = liftResourceIdObjArg(st, nodes.get(cIdx + 1), false, ctx);
                    if (dimObj == null) return null;
                    cond = new Expr.Query(OpRegistry.LEVEL_MATCHES_DIM_DYN,
                            List.of(new Expr.Load(StateLoc.CTX_DIM, ValueType.LEVEL), dimObj));
                }
            }
            case "biome" -> {
                if (nodes.size() != cIdx + 3) return null;
                CoordExpr pos = liftCoordArg(st, nodes.get(cIdx + 1), ctx);
                McArgUnpacker.ResourceRef biomeRef = unpackStaticResourceOrTag(st, nodes.get(cIdx + 2), ctx);
                if (pos == null || biomeRef == null) return null;
                Expr[] xyz = coordToExprs(pos);
                cond = new Expr.Query(OpRegistry.BIOME_MATCHES,
                        List.of(xyz[0], xyz[1], xyz[2], Expr.Const.ofObj(biomeRef.toRawString())));
                if (negated) {
                    loadedGuard = new Expr.Query(OpRegistry.POS_LOADED_IN_BOUNDS, List.of(xyz[0], xyz[1], xyz[2]));
                }
            }
            case "items" -> {
                if (nodes.size() != cIdx + 5) return null;
                String targetKind = literalAt(nodes, cIdx + 1);
                ParsedCommandNode<S> slotNode = nodes.get(cIdx + 3);
                ParsedCommandNode<S> predNode = nodes.get(cIdx + 4);
                if (!isStaticArgNode(st, slotNode) || !isStaticArgNode(st, predNode)) return null;
                String slotSpec = ctx.unpacker().unpackSlotRange(staticArgValue(st, slotNode), st.sliceOf(slotNode));
                String itemPred = st.sliceOf(predNode);
                if (slotSpec == null || slotSpec.isEmpty() || itemPred.isEmpty()) return null;
                if ("entity".equals(targetKind)) {
                    SelectorPlan sel = unpackStaticSelector(st, nodes.get(cIdx + 2), ctx);
                    if (sel == null) return null;
                    cond = new Expr.Query(OpRegistry.ITEMS_MATCH_ENTITY,
                            List.of(Expr.Const.ofObj(EntityRef.fromSelector(sel)),
                                    Expr.Const.ofString(slotSpec), Expr.Const.ofString(itemPred)));
                    triStateInt = true;
                } else if ("block".equals(targetKind)) {
                    CoordExpr pos = liftCoordArg(st, nodes.get(cIdx + 2), ctx);
                    if (pos == null) return null;
                    Expr[] xyz = coordToExprs(pos);
                    cond = new Expr.Query(OpRegistry.ITEMS_MATCH_BLOCK,
                            List.of(xyz[0], xyz[1], xyz[2],
                                    Expr.Const.ofString(slotSpec), Expr.Const.ofString(itemPred)));
                    triStateInt = true;
                } else {
                    return null;
                }
            }
            case "stopwatch" -> {
                if (nodes.size() != cIdx + 3) return null;
                ResourceId swId = unpackStaticResourceId(st, nodes.get(cIdx + 1), ctx);
                DoubleRange range = unpackStaticDoubleRange(st, nodes.get(cIdx + 2), ctx);
                if (swId == null || range == null) return null;
                cond = new Expr.Query(OpRegistry.STOPWATCH_CHECK,
                        List.of(Expr.Const.ofObj(swId), Expr.Const.ofObj(range)));
                triStateInt = true;
            }
            default -> {
                return null;
            }
        }

        if (blocksTriState) {
            if (negated) {
                Expr eqMismatch = Expr.eq(cond, Expr.Const.ofInt(-1));
                return body -> Region.of(new IrOp.If(eqMismatch, body, Region.EMPTY, true, line));
            }
            Expr geZero = new Expr.Binary(Expr.BinaryOp.GE, cond, Expr.Const.ofInt(0), ValueType.BOOL);
            return body -> Region.of(new IrOp.If(body.isEmpty() ? cond : geZero, body, Region.EMPTY, true, line));
        }
        final Expr finalCond;
        if (triStateInt) {
            finalCond = negated ? Expr.eq(cond, Expr.Const.ofInt(0)) : cond;
        } else if (negated && loadedGuard != null) {
            finalCond = Expr.and(loadedGuard, Expr.not(cond));
        } else {
            finalCond = negated ? Expr.not(cond) : cond;
        }
        return body -> Region.of(new IrOp.If(finalCond, body, Region.EMPTY, true, line));
    }

    private <S> FrameWrapper liftExecuteStore(
            StageView<S> st, int sIdx, boolean simpleLeafFollows, LiftCtx<S> ctx
    ) {
        List<ParsedCommandNode<S>> nodes = st.nodes();
        if (sIdx + 1 >= nodes.size()) return null;
        String modeLit = literalAt(nodes, sIdx);
        String targetKind = literalAt(nodes, sIdx + 1);
        if (modeLit == null || targetKind == null) return null;
        if (!"result".equals(modeLit) && !"success".equals(modeLit)) return null;
        StoreMode mode = "success".equals(modeLit) ? StoreMode.SUCCESS : StoreMode.RESULT;

        StateLoc sink;
        NumericType numType = NumericType.INT;
        double scale = 1.0;

        switch (targetKind) {
            case "score" -> {
                if (nodes.size() != sIdx + 4) return null;
                ScoreHolder staticHolder = unpackStaticScoreHolder(st, nodes.get(sIdx + 2), ctx);
                String staticObj = unpackStaticString(st, nodes.get(sIdx + 3));
                if (staticHolder instanceof ScoreHolder.Named n && n.isWildcard()) {
                    return null;
                }
                if (staticHolder != null && staticObj != null) {
                    ScoreSlot slot = makeSlot(staticHolder, staticObj, ctx);
                    if (staticHolder instanceof ScoreHolder.Selected sel) {
                        if (sel.selector().base() == SelectorPlan.SelectorBase.SELF) {
                            ScoreSlot selfSlot = makeSlot(ScoreHolder.SELF, staticObj, ctx);
                            final StateLoc selfSink = new StateLoc.Score(selfSlot);
                            final SelectorPlan selfSel = sel.selector();
                            final int line = ctx.line();
                            return body -> Region.of(new IrOp.If(
                                    new Expr.Query(OpRegistry.ENTITY_COUNT, List.of(Expr.Const.ofObj(selfSel))),
                                    Region.of(new IrOp.CaptureResult(mode, selfSink, NumericType.INT, 1.0, body, line)),
                                    Region.EMPTY, false, line));
                        }
                        return null;
                    }
                    sink = new StateLoc.Score(slot);
                } else {
                    // Dynamic holder or dynamic objective: preserve exact Vanilla eager resolution & single-leaf capture.
                    // For forking/conditional sub-chains, return null so ParameterizedChainBlueprint handles fail-closed.
                    if (!simpleLeafFollows) {
                        return null;
                    }
                    Expr rawHolder = liftScoreHolderRawArg(st, nodes.get(sIdx + 2), ctx);
                    Expr objName = liftObjectiveNameExpr(st, nodes.get(sIdx + 3), ctx);
                    if (rawHolder == null || objName == null) {
                        return null;
                    }
                    final int objLocal = localSeq.getAndIncrement();
                    final int holderLocal = localSeq.getAndIncrement();
                    final int valLocal = localSeq.getAndIncrement();
                    final int line = ctx.line();
                    return body -> {
                        StateLoc.Local objLoc = new StateLoc.Local(objLocal, ValueType.OBJECT);
                        StateLoc.Local holderLoc = new StateLoc.Local(holderLocal, ValueType.OBJECT);
                        StateLoc.Local valLoc = new StateLoc.Local(valLocal, ValueType.INT);
                        IrOp resObj = new IrOp.WriteState(
                                objLoc, new Expr.Query(OpRegistry.SCORE_RESOLVE_OBJECTIVE, List.of(objName)), false, line);
                        IrOp resHolder = new IrOp.WriteState(
                                holderLoc, new Expr.Query(OpRegistry.SCORE_RESOLVE_HOLDER, List.of(rawHolder)), false, line);
                        Expr bothValid = Expr.and(
                                new Expr.Unary(Expr.UnaryOp.NOT_NULL, new Expr.Load(objLoc, ValueType.OBJECT), ValueType.BOOL),
                                new Expr.Unary(Expr.UnaryOp.NOT_NULL, new Expr.Load(holderLoc, ValueType.OBJECT), ValueType.BOOL));
                        IrOp capture = new IrOp.CaptureResult(mode, valLoc, NumericType.INT, 1.0, body, line);
                        IrOp commitDyn = new IrOp.Intrinsic(
                                OpRegistry.SCORE_STORE_DYN,
                                List.of(new Expr.Load(holderLoc, ValueType.OBJECT),
                                        new Expr.Load(objLoc, ValueType.OBJECT),
                                        new Expr.Load(valLoc, ValueType.INT)),
                                -1, line);
                        return Region.of(resObj, resHolder,
                                new IrOp.If(bothValid, Region.of(capture, commitDyn), Region.EMPTY, false, line));
                    };
                }
            }
            case "storage" -> {
                if (nodes.size() != sIdx + 6) return null;
                ResourceId staticNs = unpackStaticResourceId(st, nodes.get(sIdx + 2), ctx);
                CompiledPath staticPath = liftNbtPathArg(st, nodes.get(sIdx + 3), ctx);
                String typeLit = literalAt(nodes, sIdx + 4);
                Double staticSc = unpackStaticDouble(st, nodes.get(sIdx + 5));
                if (typeLit == null) return null;
                numType = parseNumericType(typeLit);
                if (numType == null) return null;
                if (staticNs != null && staticPath != null && staticSc != null) {
                    scale = staticSc;
                    sink = new StateLoc.Storage(staticNs, staticPath);
                } else {
                    Expr nsObj = liftResourceIdObjArg(st, nodes.get(sIdx + 2), false, ctx);
                    LiftedNbtPath dynPath = liftDynamicNbtPath(st, nodes.get(sIdx + 3), ctx);
                    Expr scaleExpr = liftDoubleArg(st, nodes.get(sIdx + 5), ctx);
                    if (nsObj == null || dynPath == null || scaleExpr == null) return null;
                    Expr pathObj = buildDynamicPathObjExpr(dynPath, ctx);
                    if (pathObj == null) return null;
                    final NumericType fNum = numType;
                    final int line = ctx.line();
                    return body -> {
                        int valLocal = localSeq.getAndIncrement();
                        StateLoc.Local valLoc = new StateLoc.Local(valLocal, ValueType.INT);
                        IrOp capture = new IrOp.CaptureResult(mode, valLoc, NumericType.INT, 1.0, body, line);
                        IrOp commitDyn = new IrOp.Intrinsic(
                                OpRegistry.NBT_STORE_DYN,
                                List.of(Expr.Const.ofInt(0), nsObj, pathObj,
                                        Expr.Const.ofInt(fNum.ordinal()), scaleExpr,
                                        new Expr.Load(valLoc, ValueType.INT)),
                                -1, line);
                        return Region.of(capture, commitDyn);
                    };
                }
            }
            case "entity" -> {
                if (nodes.size() != sIdx + 6) return null;
                SelectorPlan sel = unpackStaticSelector(st, nodes.get(sIdx + 2), ctx);
                CompiledPath staticPath = unpackStaticNbtPath(st, nodes.get(sIdx + 3), ctx);
                String typeLit = literalAt(nodes, sIdx + 4);
                Double staticSc = unpackStaticDouble(st, nodes.get(sIdx + 5));
                if (typeLit == null) return null;
                numType = parseNumericType(typeLit);
                if (numType == null) return null;
                if (sel != null && staticPath != null && staticSc != null) {
                    scale = staticSc;
                    EntityFieldId fieldId = EntityFieldId.fromNbtPath(staticPath.rawPath());
                    if (sel.isSelfOnly()) {
                        EntityRef ref = EntityRef.fromSelector(sel);
                        sink = (fieldId != null && isDirectScalarEntityField(fieldId))
                                ? new StateLoc.EntityField(ref, fieldId)
                                : new StateLoc.EntityPath(ref, staticPath);
                    } else if (sel.isSingleEntity()) {
                        // Eagerly resolve single entity target BEFORE child runs (matching Vanilla EntityArgument.getEntity!).
                        final int targetLocal = localSeq.getAndIncrement();
                        final EntityRef selRef = EntityRef.fromSelector(sel);
                        final EntityRef localRef = new EntityRef.EntityLocal(
                                targetLocal, sel.base() == SelectorPlan.SelectorBase.SELF);
                        final StateLoc localSink = (fieldId != null && isDirectScalarEntityField(fieldId))
                                ? new StateLoc.EntityField(localRef, fieldId)
                                : new StateLoc.EntityPath(localRef, staticPath);
                        final NumericType fNum = numType;
                        final double fScale = scale;
                        final int line = ctx.line();
                        return body -> {
                            IrOp resolve = new IrOp.Intrinsic(OpRegistry.RESOLVE_ENTITY,
                                    List.of(Expr.Const.ofObj(selRef)), targetLocal, line);
                            Expr notNull = new Expr.Unary(Expr.UnaryOp.NOT_NULL,
                                    new Expr.Load(new StateLoc.Local(targetLocal, ValueType.ENTITY), ValueType.ENTITY),
                                    ValueType.BOOL);
                            return Region.of(resolve, new IrOp.If(notNull,
                                    Region.of(new IrOp.CaptureResult(mode, localSink, fNum, fScale, body, line)),
                                    Region.EMPTY, false, line));
                        };
                    } else {
                        return null;
                    }
                } else {
                    if (sel != null && !sel.isSingleEntity()) return null;
                    LiftedNbtPath dynPath = liftDynamicNbtPath(st, nodes.get(sIdx + 3), ctx);
                    Expr scaleExpr = liftDoubleArg(st, nodes.get(sIdx + 5), ctx);
                    if (dynPath == null || scaleExpr == null) return null;
                    Expr pathObj = buildDynamicPathObjExpr(dynPath, ctx);
                    if (pathObj == null) return null;
                    final NumericType fNum = numType;
                    final int line = ctx.line();
                    if (sel != null && sel.isSelfOnly()) {
                        return body -> {
                            int valLocal = localSeq.getAndIncrement();
                            StateLoc.Local valLoc = new StateLoc.Local(valLocal, ValueType.INT);
                            IrOp capture = new IrOp.CaptureResult(mode, valLoc, NumericType.INT, 1.0, body, line);
                            IrOp commitDyn = new IrOp.Intrinsic(
                                    OpRegistry.NBT_STORE_DYN,
                                    List.of(Expr.Const.ofInt(1), Expr.Const.ofObj(EntityRef.SELF), pathObj,
                                            Expr.Const.ofInt(fNum.ordinal()), scaleExpr,
                                            new Expr.Load(valLoc, ValueType.INT)),
                                    -1, line);
                            return Region.of(capture, commitDyn);
                        };
                    }
                    if (sel != null && sel.isSingleEntity()) {
                        final int targetLocal = localSeq.getAndIncrement();
                        final EntityRef selRef = EntityRef.fromSelector(sel);
                        return body -> {
                            IrOp resolve = new IrOp.Intrinsic(OpRegistry.RESOLVE_ENTITY,
                                    List.of(Expr.Const.ofObj(selRef)), targetLocal, line);
                            StateLoc.Local entLoc = new StateLoc.Local(targetLocal, ValueType.ENTITY);
                            Expr notNull = new Expr.Unary(Expr.UnaryOp.NOT_NULL,
                                    new Expr.Load(entLoc, ValueType.ENTITY), ValueType.BOOL);
                            int valLocal = localSeq.getAndIncrement();
                            StateLoc.Local valLoc = new StateLoc.Local(valLocal, ValueType.INT);
                            IrOp capture = new IrOp.CaptureResult(mode, valLoc, NumericType.INT, 1.0, body, line);
                            IrOp commitDyn = new IrOp.Intrinsic(
                                    OpRegistry.NBT_STORE_DYN,
                                    List.of(Expr.Const.ofInt(1), new Expr.Load(entLoc, ValueType.ENTITY), pathObj,
                                            Expr.Const.ofInt(fNum.ordinal()), scaleExpr,
                                            new Expr.Load(valLoc, ValueType.INT)),
                                    -1, line);
                            return Region.of(resolve, new IrOp.If(notNull, Region.of(capture, commitDyn), Region.EMPTY, false, line));
                        };
                    }
                    return null;
                }
            }
            case "block" -> {
                if (nodes.size() != sIdx + 6) return null;
                CoordExpr pos = liftCoordArg(st, nodes.get(sIdx + 2), ctx);
                CompiledPath staticPath = unpackStaticNbtPath(st, nodes.get(sIdx + 3), ctx);
                String typeLit = literalAt(nodes, sIdx + 4);
                Double staticSc = unpackStaticDouble(st, nodes.get(sIdx + 5));
                if (pos == null || typeLit == null) return null;
                numType = parseNumericType(typeLit);
                if (numType == null) return null;
                if (!pos.isPureLocal() && !pos.usesMacro() && staticPath != null && staticSc != null) {
                    scale = staticSc;
                    sink = new StateLoc.BlockPath(pos, staticPath);
                } else {
                    LiftedNbtPath dynPath = liftDynamicNbtPath(st, nodes.get(sIdx + 3), ctx);
                    Expr scaleExpr = liftDoubleArg(st, nodes.get(sIdx + 5), ctx);
                    if (dynPath == null || scaleExpr == null) return null;
                    Expr pathObj = buildDynamicPathObjExpr(dynPath, ctx);
                    if (pathObj == null) return null;
                    Expr[] xyz = coordToExprs(pos);
                    Expr posVec = new Expr.Vec3(xyz[0], xyz[1], xyz[2]);
                    final NumericType fNum = numType;
                    final int line = ctx.line();
                    return body -> {
                        int valLocal = localSeq.getAndIncrement();
                        StateLoc.Local valLoc = new StateLoc.Local(valLocal, ValueType.INT);
                        IrOp capture = new IrOp.CaptureResult(mode, valLoc, NumericType.INT, 1.0, body, line);
                        IrOp commitDyn = new IrOp.Intrinsic(
                                OpRegistry.NBT_STORE_DYN,
                                List.of(Expr.Const.ofInt(2), posVec, pathObj,
                                        Expr.Const.ofInt(fNum.ordinal()), scaleExpr,
                                        new Expr.Load(valLoc, ValueType.INT)),
                                -1, line);
                        return Region.of(capture, commitDyn);
                    };
                }
            }
            case "bossbar" -> {
                if (nodes.size() != sIdx + 4) return null;
                ResourceId id = unpackStaticResourceId(st, nodes.get(sIdx + 2), ctx);
                String attr = literalAt(nodes, sIdx + 3);
                if (id == null || (!"value".equals(attr) && !"max".equals(attr))) return null;
                sink = new StateLoc.Bossbar(id, "max".equals(attr));
            }
            default -> {
                return null;
            }
        }
        final StateLoc fSink = sink;
        final NumericType fNum = numType;
        final double fScale = scale;
        final int line = ctx.line();
        return body -> Region.of(new IrOp.CaptureResult(mode, fSink, fNum, fScale, body, line));
    }

    // ---- Proven Hot Leaf Command Lifters ----

    private <S> List<IrOp> liftLeafStage(
            StageView<S> st,
            String head,
            boolean selfNonPlayer,
            boolean insideCaptureResult,
            LiftCtx<S> ctx
    ) {
        return switch (head) {
            case "scoreboard" -> liftScoreboard(st, ctx);
            case "tag" -> liftTag(st, ctx);
            case "kill" -> liftKill(st, ctx);
            case "tp", "teleport" -> liftTeleport(st, 1, ctx);
            case "rotate" -> liftRotate(st, ctx);
            case "data" -> liftData(st, insideCaptureResult, ctx);
            case "function" -> liftFunctionCall(st, ctx);
            case "return" -> liftReturn(st, ctx);
            case "time" -> liftTimeQuery(st, ctx);
            case "random" -> liftRandom(st, ctx);
            case "item" -> liftItemReplaceEntity(st, selfNonPlayer, ctx);
            default -> null;
        };
    }

    private <S> List<IrOp> liftScoreboard(StageView<S> st, LiftCtx<S> ctx) {
        List<ParsedCommandNode<S>> nodes = st.nodes();
        if (nodes.size() < 4 || !isLiteral(nodes.get(1), "players")) return null;
        String action = literalAt(nodes, 2);
        if (action == null) return null;
        int line = ctx.line();

        ScoreHolder staticHolder = unpackStaticScoreHolder(st, nodes.get(3), ctx);

        if ("reset".equals(action)) {
            if (nodes.size() == 4) {
                if (staticHolder != null) {
                    return List.of(new IrOp.Intrinsic(OpRegistry.SCORE_RESET_ALL,
                            List.of(Expr.Const.ofObj(staticHolder), Expr.Const.ofString("")), -1, line));
                }
                Expr dynHolder = liftScoreHolderHandleArg(st, nodes.get(3), ctx);
                if (dynHolder == null) return null;
                return List.of(new IrOp.Intrinsic(OpRegistry.SCORE_MUTATE_DYN,
                        List.of(dynHolder, new Expr.Const(null, ValueType.OBJECT),
                                Expr.Const.ofInt(ScoreArithKind.RESET.ordinal()), Expr.Const.ofInt(1)),
                        -1, line));
            }
            if (nodes.size() == 5) {
                String staticObj = unpackStaticString(st, nodes.get(4));
                if (staticHolder != null && staticObj != null) {
                    boolean isWildcard = staticHolder instanceof ScoreHolder.Named n && "*".equals(n.name());
                    ScoreSlot slot = makeSlot(staticHolder, staticObj, ctx);
                    if (isWildcard) {
                        return List.of(new IrOp.Intrinsic(OpRegistry.SCORE_RESET_ALL,
                                List.of(Expr.Const.ofObj(staticHolder), Expr.Const.ofString(staticObj)), -1, line));
                    }
                    if (isComplexSlot(slot)) {
                        return List.of(complexScoreOp(slot, ScoreArithKind.RESET, Expr.ZERO_INT, line));
                    }
                    return List.of(new IrOp.Intrinsic(OpRegistry.SCORE_RESET, List.of(Expr.Const.ofObj(slot)), -1, line));
                }
                Expr dynHolder = liftScoreHolderHandleArg(st, nodes.get(3), ctx);
                Expr dynObj = liftObjectiveHandleArg(st, nodes.get(4), ctx);
                if (dynHolder == null || dynObj == null) return null;
                return List.of(new IrOp.Intrinsic(OpRegistry.SCORE_MUTATE_DYN,
                        List.of(dynHolder, dynObj,
                                Expr.Const.ofInt(ScoreArithKind.RESET.ordinal()), Expr.ZERO_INT),
                        -1, line));
            }
            return null;
        }

        if (nodes.size() < 5) return null;
        String staticObj = unpackStaticString(st, nodes.get(4));

        if (staticHolder != null && staticObj != null) {
            // Static holder + static objective: preserve exact existing static ScoreSlot IR & Mem2Reg!
            ScoreSlot dst = makeSlot(staticHolder, staticObj, ctx);
            StateLoc.Score dstLoc = new StateLoc.Score(dst);
            boolean complexDst = isComplexSlot(dst);

            return switch (action) {
                case "get" -> {
                    if (nodes.size() != 5) yield null;
                    yield List.of(complexDst
                            ? complexScoreOp(dst, ScoreArithKind.GET, Expr.ZERO_INT, line)
                            : new IrOp.Intrinsic(OpRegistry.SCORE_GET, List.of(Expr.Const.ofObj(dst)), -1, line));
                }
                case "enable" -> {
                    if (nodes.size() != 5) yield null;
                    yield List.of(complexDst
                            ? complexScoreOp(dst, ScoreArithKind.ENABLE, Expr.ZERO_INT, line)
                            : new IrOp.Intrinsic(OpRegistry.SCORE_ENABLE, List.of(Expr.Const.ofObj(dst)), -1, line));
                }
                case "set", "add", "remove" -> {
                    if (nodes.size() != 6) yield null;
                    Expr rhs = liftIntArg(st, nodes.get(5), ctx);
                    if (rhs == null) yield null;
                    ScoreArithKind kind = switch (action) {
                        case "set" -> ScoreArithKind.SET;
                        case "add" -> ScoreArithKind.ADD;
                        default -> ScoreArithKind.SUB;
                    };
                    if (complexDst) {
                        yield List.of(complexScoreOp(dst, kind, rhs, line));
                    }
                    Expr val = switch (kind) {
                        case SET -> rhs;
                        case ADD -> Expr.add(new Expr.Load(dstLoc, ValueType.INT), rhs, ValueType.INT);
                        default -> Expr.sub(new Expr.Load(dstLoc, ValueType.INT), rhs, ValueType.INT);
                    };
                    yield List.of(new IrOp.WriteState(dstLoc, val, true, line));
                }
                case "operation" -> {
                    if (nodes.size() != 8) yield null;
                    ScoreArithKind kind = unpackScoreOp(st, nodes.get(5), ctx);
                    if (kind == null) yield null;
                    ScoreHolder staticSrcHolder = unpackStaticScoreHolder(st, nodes.get(6), ctx);
                    String staticSrcObj = unpackStaticString(st, nodes.get(7));
                    if (staticSrcHolder != null && staticSrcObj != null) {
                        ScoreSlot src = makeSlot(staticSrcHolder, staticSrcObj, ctx);
                        StateLoc.Score srcLoc = new StateLoc.Score(src);
                        Expr srcLoad = new Expr.Load(srcLoc, ValueType.INT);
                        if (complexDst || isComplexSlot(src)) {
                            yield List.of(complexScoreOp(dst, kind, srcLoad, line));
                        }
                        yield switch (kind) {
                            case ASSIGN -> List.of(new IrOp.WriteState(dstLoc, srcLoad, true, line));
                            case ADD -> List.of(new IrOp.WriteState(dstLoc, Expr.add(new Expr.Load(dstLoc, ValueType.INT), srcLoad, ValueType.INT), true, line));
                            case SUB -> List.of(new IrOp.WriteState(dstLoc, Expr.sub(new Expr.Load(dstLoc, ValueType.INT), srcLoad, ValueType.INT), true, line));
                            case MUL -> List.of(new IrOp.WriteState(dstLoc, Expr.mul(new Expr.Load(dstLoc, ValueType.INT), srcLoad, ValueType.INT), true, line));
                            case MIN -> List.of(new IrOp.WriteState(dstLoc, new Expr.Binary(Expr.BinaryOp.MIN, new Expr.Load(dstLoc, ValueType.INT), srcLoad, ValueType.INT), true, line));
                            case MAX -> List.of(new IrOp.WriteState(dstLoc, new Expr.Binary(Expr.BinaryOp.MAX, new Expr.Load(dstLoc, ValueType.INT), srcLoad, ValueType.INT), true, line));
                            case DIV -> List.of(new IrOp.Intrinsic(OpRegistry.SCORE_DIV, List.of(Expr.Const.ofObj(dst), srcLoad), -1, line));
                            case MOD -> List.of(new IrOp.Intrinsic(OpRegistry.SCORE_MOD, List.of(Expr.Const.ofObj(dst), srcLoad), -1, line));
                            case SWAP -> List.of(new IrOp.Intrinsic(OpRegistry.SCORE_SWAP, List.of(Expr.Const.ofObj(dst), Expr.Const.ofObj(src)), -1, line));
                            default -> null;
                        };
                    }
                    // Static dst, dynamic src -> atomic SCORE_OP_DYN
                    Expr dstH = Expr.Const.ofObj(staticHolder);
                    Expr dstO = new Expr.Query(OpRegistry.SCORE_RESOLVE_OBJECTIVE, List.of(Expr.Const.ofString(staticObj)));
                    Expr srcH = liftScoreHolderHandleArg(st, nodes.get(6), ctx);
                    Expr srcO = liftObjectiveHandleArg(st, nodes.get(7), ctx);
                    if (srcH == null || srcO == null) yield null;
                    yield List.of(new IrOp.Intrinsic(OpRegistry.SCORE_OP_DYN,
                            List.of(dstH, dstO, Expr.Const.ofInt(kind.ordinal()), srcH, srcO), -1, line));
                }
                default -> null;
            };
        }

        // Dynamic holder and/or dynamic objective -> value-oriented SSA micro-ops!
        Expr dstH = liftScoreHolderHandleArg(st, nodes.get(3), ctx);
        Expr dstO = liftObjectiveHandleArg(st, nodes.get(4), ctx);
        if (dstH == null || dstO == null) return null;

        return switch (action) {
            case "get" -> {
                if (nodes.size() != 5) yield null;
                yield List.of(new IrOp.Intrinsic(OpRegistry.SCORE_GET_DYN, List.of(dstH, dstO), -1, line));
            }
            case "enable" -> {
                if (nodes.size() != 5) yield null;
                yield List.of(new IrOp.Intrinsic(OpRegistry.SCORE_MUTATE_DYN,
                        List.of(dstH, dstO, Expr.Const.ofInt(ScoreArithKind.ENABLE.ordinal()), Expr.ZERO_INT),
                        -1, line));
            }
            case "set", "add", "remove" -> {
                if (nodes.size() != 6) yield null;
                Expr rhs = liftIntArg(st, nodes.get(5), ctx);
                if (rhs == null) yield null;
                ScoreArithKind kind = switch (action) {
                    case "set" -> ScoreArithKind.SET;
                    case "add" -> ScoreArithKind.ADD;
                    default -> ScoreArithKind.SUB;
                };
                yield List.of(new IrOp.Intrinsic(OpRegistry.SCORE_MUTATE_DYN,
                        List.of(dstH, dstO, Expr.Const.ofInt(kind.ordinal()), rhs), -1, line));
            }
            case "operation" -> {
                if (nodes.size() != 8) yield null;
                ScoreArithKind kind = unpackScoreOp(st, nodes.get(5), ctx);
                Expr srcH = liftScoreHolderHandleArg(st, nodes.get(6), ctx);
                Expr srcO = liftObjectiveHandleArg(st, nodes.get(7), ctx);
                if (kind == null || srcH == null || srcO == null) yield null;
                yield List.of(new IrOp.Intrinsic(OpRegistry.SCORE_OP_DYN,
                        List.of(dstH, dstO, Expr.Const.ofInt(kind.ordinal()), srcH, srcO), -1, line));
            }
            default -> null;
        };
    }

    private <S> List<IrOp> liftTag(StageView<S> st, LiftCtx<S> ctx) {
        List<ParsedCommandNode<S>> nodes = st.nodes();
        if (nodes.size() != 4) return null;
        String action = literalAt(nodes, 2);
        if (!"add".equals(action) && !"remove".equals(action)) {
            return null;
        }
        SelectorPlan sel = unpackStaticSelector(st, nodes.get(1), ctx);
        String staticTag = unpackStaticString(st, nodes.get(3));
        if (sel != null && staticTag != null) {
            return List.of(new IrOp.WriteState(
                    new StateLoc.EntityTag(EntityRef.fromSelector(sel), staticTag),
                    Expr.Const.ofBool("add".equals(action)),
                    true, ctx.line()));
        }
        Expr targetObj = sel != null
                ? Expr.Const.ofObj(EntityRef.fromSelector(sel))
                : liftEntityTargetObjArg(st, nodes.get(1), ctx);
        Expr tagExpr = staticTag != null
                ? Expr.Const.ofString(staticTag)
                : liftStringArg(st, nodes.get(3), ctx);
        if (targetObj == null || tagExpr == null) {
            return null;
        }
        // Single-entity dynamic selector -> direct plain-Entity SSA path (ENTITY_RESOLVE_DYN -> ENTITY_TAG_LOCAL)
        SpineStageView.DynamicSelectorSlot dynSlot = sel == null ? dynamicSelectorOf(st, nodes.get(1)) : null;
        if (dynSlot != null && dynSlot.hints().isGuaranteedSingle()) {
            Expr entExpr = new Expr.Query(OpRegistry.ENTITY_RESOLVE_DYN, List.of(targetObj));
            return List.of(new IrOp.Intrinsic(OpRegistry.ENTITY_TAG_LOCAL,
                    List.of(entExpr, tagExpr, Expr.Const.ofBool("add".equals(action))),
                    -1, ctx.line()));
        }
        return List.of(new IrOp.Intrinsic(OpRegistry.ENTITY_TAG_MODIFY_DYN,
                List.of(targetObj, tagExpr, Expr.Const.ofBool("add".equals(action))),
                -1, ctx.line()));
    }

    private <S> List<IrOp> liftKill(StageView<S> st, LiftCtx<S> ctx) {
        List<ParsedCommandNode<S>> nodes = st.nodes();
        EntityRef ref;
        if (nodes.size() == 1) {
            ref = EntityRef.SELF;
        } else if (nodes.size() == 2) {
            ref = liftEntityRefArg(st, nodes.get(1), ctx);
            if (ref == null) return null;
        } else {
            return null;
        }
        return List.of(new IrOp.Intrinsic(OpRegistry.ENTITY_KILL, List.of(Expr.Const.ofObj(ref)), -1, ctx.line()));
    }

    private <S> List<IrOp> liftTeleport(StageView<S> st, int baseIdx, LiftCtx<S> ctx) {
        List<ParsedCommandNode<S>> nodes = st.nodes();
        int argCount = nodes.size() - baseIdx;
        int line = ctx.line();
        if (argCount == 1) {
            // `tp <location>` OR `tp <destination_entity>`
            CoordExpr pos = liftCoordArg(st, nodes.get(baseIdx), ctx);
            if (pos != null) {
                Expr[] xyz = coordToExprs(pos);
                return List.of(new IrOp.Intrinsic(OpRegistry.ENTITY_TELEPORT,
                        List.of(Expr.Const.ofObj(EntityRef.SELF), xyz[0], xyz[1], xyz[2],
                                Expr.ZERO_FLT, Expr.ZERO_FLT, Expr.FALSE), -1, line));
            }
            EntityRef dst = liftEntityRefArg(st, nodes.get(baseIdx), ctx);
            if (dst != null) {
                return List.of(new IrOp.Intrinsic(OpRegistry.ENTITY_TELEPORT_TO_ENTITY,
                        List.of(Expr.Const.ofObj(EntityRef.SELF), Expr.Const.ofObj(dst)), -1, line));
            }
            return null;
        }
        if (argCount == 2) {
            EntityRef src = liftEntityRefArg(st, nodes.get(baseIdx), ctx);
            CoordExpr pos = liftCoordArg(st, nodes.get(baseIdx + 1), ctx);
            if (src != null) {
                if (pos != null) {
                    Expr[] xyz = coordToExprs(pos);
                    return List.of(new IrOp.Intrinsic(OpRegistry.ENTITY_TELEPORT,
                            List.of(Expr.Const.ofObj(src), xyz[0], xyz[1], xyz[2],
                                    Expr.ZERO_FLT, Expr.ZERO_FLT, Expr.FALSE), -1, line));
                }
                EntityRef dst = liftEntityRefArg(st, nodes.get(baseIdx + 1), ctx);
                if (dst != null) {
                    return List.of(new IrOp.Intrinsic(OpRegistry.ENTITY_TELEPORT_TO_ENTITY,
                            List.of(Expr.Const.ofObj(src), Expr.Const.ofObj(dst)), -1, line));
                }
                return null;
            }
            if (pos != null) {
                Expr singleEnt = liftGuaranteedSingleDynamicEntityExpr(st, nodes.get(baseIdx), ctx);
                if (singleEnt != null) {
                    Expr[] xyz = coordToExprs(pos);
                    return List.of(new IrOp.Intrinsic(OpRegistry.ENTITY_TELEPORT_LOCAL,
                            List.of(singleEnt, xyz[0], xyz[1], xyz[2],
                                    Expr.ZERO_FLT, Expr.ZERO_FLT, Expr.FALSE), -1, line));
                }
            }
            return null;
        }
        if (argCount == 3) {
            // `tp <targets> <location> <rotation>`
            CoordExpr pos = liftCoordArg(st, nodes.get(baseIdx + 1), ctx);
            RotExpr rot = liftRotArg(st, nodes.get(baseIdx + 2), ctx);
            if (pos == null || rot == null) return null;
            EntityRef src = liftEntityRefArg(st, nodes.get(baseIdx), ctx);
            Expr[] xyz = coordToExprs(pos);
            Expr[] yp = rotToExprs(rot);
            if (src != null) {
                return List.of(new IrOp.Intrinsic(OpRegistry.ENTITY_TELEPORT,
                        List.of(Expr.Const.ofObj(src), xyz[0], xyz[1], xyz[2], yp[0], yp[1], Expr.TRUE), -1, line));
            }
            Expr singleEnt = liftGuaranteedSingleDynamicEntityExpr(st, nodes.get(baseIdx), ctx);
            if (singleEnt != null) {
                return List.of(new IrOp.Intrinsic(OpRegistry.ENTITY_TELEPORT_LOCAL,
                        List.of(singleEnt, xyz[0], xyz[1], xyz[2], yp[0], yp[1], Expr.TRUE), -1, line));
            }
            return null;
        }
        if (argCount >= 4 && isLiteral(nodes.get(baseIdx + 2), "facing")) {
            EntityRef src = liftEntityRefArg(st, nodes.get(baseIdx), ctx);
            CoordExpr pos = liftCoordArg(st, nodes.get(baseIdx + 1), ctx);
            if (src == null || pos == null) return null;
            Expr[] xyz = coordToExprs(pos);
            if (argCount == 4 && !isLiteral(nodes.get(baseIdx + 3), "entity")) {
                CoordExpr facePos = liftCoordArg(st, nodes.get(baseIdx + 3), ctx);
                if (facePos == null) return null;
                Expr[] fxyz = coordToExprs(facePos);
                return List.of(new IrOp.Intrinsic(OpRegistry.ENTITY_TELEPORT_FACING,
                        List.of(Expr.Const.ofObj(src), xyz[0], xyz[1], xyz[2],
                                Expr.FALSE, Expr.Const.ofObj(EntityRef.SELF), Expr.ZERO_INT,
                                fxyz[0], fxyz[1], fxyz[2]), -1, line));
            }
            if ((argCount == 5 || argCount == 6) && isLiteral(nodes.get(baseIdx + 3), "entity")) {
                EntityRef faceRef = liftEntityRefArg(st, nodes.get(baseIdx + 4), ctx);
                if (faceRef == null) return null;
                AnchorKind anch = AnchorKind.FEET;
                if (argCount == 6) {
                    anch = unpackAnchor(st, nodes.get(baseIdx + 5), ctx);
                    if (anch == null) return null;
                }
                return List.of(new IrOp.Intrinsic(OpRegistry.ENTITY_TELEPORT_FACING,
                        List.of(Expr.Const.ofObj(src), xyz[0], xyz[1], xyz[2],
                                Expr.TRUE, Expr.Const.ofObj(faceRef), Expr.Const.ofInt(anch.flagBit()),
                                Expr.ZERO_DBL, Expr.ZERO_DBL, Expr.ZERO_DBL), -1, line));
            }
        }
        return null;
    }

    private <S> List<IrOp> liftRotate(StageView<S> st, LiftCtx<S> ctx) {
        List<ParsedCommandNode<S>> nodes = st.nodes();
        if (nodes.size() < 3) return null;
        int line = ctx.line();
        SelectorPlan staticSel = unpackStaticSelector(st, nodes.get(1), ctx);
        if (staticSel == null && nodes.size() == 3) {
            // Dynamic single-entity target (`rotate <dynTarget> <yaw> <pitch>`): plain-Entity SSA path!
            Expr dynTargetObj = liftEntityTargetObjArg(st, nodes.get(1), ctx);
            RotExpr rot = liftRotArg(st, nodes.get(2), ctx);
            if (dynTargetObj != null && rot != null) {
                Expr entExpr = new Expr.Query(OpRegistry.ENTITY_RESOLVE_DYN, List.of(dynTargetObj));
                Expr[] yp = rotToExprs(rot);
                return List.of(new IrOp.Intrinsic(OpRegistry.ENTITY_ROTATE_LOCAL,
                        List.of(entExpr, yp[0], yp[1],
                                Expr.Const.ofBool(rot.yaw().relative()), Expr.Const.ofBool(rot.pitch().relative())),
                        -1, line));
            }
        }
        EntityRef ref = liftEntityRefArg(st, nodes.get(1), ctx);
        if (ref == null) return null;

        if (nodes.size() == 3) {
            RotExpr rot = liftRotArg(st, nodes.get(2), ctx);
            if (rot == null) return null;
            Expr[] yp = rotToExprs(rot);
            return List.of(new IrOp.Intrinsic(OpRegistry.ENTITY_ROTATE,
                    List.of(Expr.Const.ofObj(ref), yp[0], yp[1],
                            Expr.Const.ofBool(rot.yaw().relative()), Expr.Const.ofBool(rot.pitch().relative())),
                    -1, line));
        }
        if (isLiteral(nodes.get(2), "facing")) {
            if (nodes.size() == 4 && !isLiteral(nodes.get(3), "entity")) {
                CoordExpr facePos = liftCoordArg(st, nodes.get(3), ctx);
                if (facePos == null) return null;
                Expr[] fxyz = coordToExprs(facePos);
                return List.of(new IrOp.Intrinsic(OpRegistry.ENTITY_ROTATE_FACING,
                        List.of(Expr.Const.ofObj(ref), Expr.FALSE, Expr.Const.ofObj(EntityRef.SELF),
                                Expr.ZERO_INT, fxyz[0], fxyz[1], fxyz[2]), -1, line));
            }
            if ((nodes.size() == 5 || nodes.size() == 6) && isLiteral(nodes.get(3), "entity")) {
                EntityRef faceRef = liftEntityRefArg(st, nodes.get(4), ctx);
                if (faceRef == null) return null;
                AnchorKind anch = AnchorKind.FEET;
                if (nodes.size() == 6) {
                    anch = unpackAnchor(st, nodes.get(5), ctx);
                    if (anch == null) return null;
                }
                return List.of(new IrOp.Intrinsic(OpRegistry.ENTITY_ROTATE_FACING,
                        List.of(Expr.Const.ofObj(ref), Expr.TRUE, Expr.Const.ofObj(faceRef),
                                Expr.Const.ofInt(anch.flagBit()), Expr.ZERO_DBL, Expr.ZERO_DBL, Expr.ZERO_DBL),
                        -1, line));
            }
        }
        return null;
    }

    private <S> List<IrOp> liftData(StageView<S> st, boolean insideCaptureResult, LiftCtx<S> ctx) {
        List<ParsedCommandNode<S>> nodes = st.nodes();
        if (nodes.size() < 4) return null;
        String action = literalAt(nodes, 1);
        String targetKind = literalAt(nodes, 2);
        if (action == null || targetKind == null) return null;
        int line = ctx.line();

        return switch (targetKind) {
            case "storage" -> liftDataStorage(st, action, line, ctx);
            case "entity" -> liftDataEntity(st, action, line, insideCaptureResult, ctx);
            case "block" -> liftDataBlock(st, action, line, ctx);
            default -> null;
        };
    }

    private <S> List<IrOp> liftDataStorage(StageView<S> st, String action, int line, LiftCtx<S> ctx) {
        List<ParsedCommandNode<S>> nodes = st.nodes();
        ResourceId staticNs = unpackStaticResourceId(st, nodes.get(3), ctx);

        return switch (action) {
            case "get" -> {
                if (nodes.size() == 4) {
                    if (staticNs != null) {
                        yield List.of(storageOp(staticNs, CompiledPath.ROOT, StorageOpKind.GET, NbtValueExpr.NONE, Expr.Const.ofDouble(1.0), line));
                    }
                    Expr nsObj = liftResourceIdObjArg(st, nodes.get(3), false, ctx);
                    if (nsObj == null) yield null;
                    Expr root = new Expr.Query(OpRegistry.NBT_STORAGE_ROOT, List.of(nsObj));
                    yield List.of(new IrOp.Intrinsic(OpRegistry.NBT_TAG_TO_SCALED_INT,
                            List.of(root, Expr.Const.ofDouble(1.0), Expr.FALSE), -1, line));
                }
                if (nodes.size() == 5 || nodes.size() == 6) {
                    boolean hasScale = nodes.size() == 6;
                    Expr scaleExpr = hasScale
                            ? liftDoubleArg(st, nodes.get(5), ctx)
                            : Expr.Const.ofDouble(1.0);
                    if (scaleExpr == null) yield null;
                    CompiledPath staticPath = liftNbtPathArg(st, nodes.get(4), ctx);
                    if (staticNs != null && staticPath != null) {
                        yield List.of(storageOp(staticNs, staticPath, StorageOpKind.GET, NbtValueExpr.NONE, scaleExpr, line));
                    }
                    Expr nsObj = liftResourceIdObjArg(st, nodes.get(3), false, ctx);
                    LiftedNbtPath dynPath = liftDynamicNbtPath(st, nodes.get(4), ctx);
                    if (nsObj == null || dynPath == null) yield null;
                    if (dynPath.isSimpleKeyIndexChain()) {
                        Expr root = new Expr.Query(OpRegistry.NBT_STORAGE_ROOT, List.of(nsObj));
                        Expr leaf = buildSimpleNavExpr(root, dynPath, ctx);
                        yield List.of(new IrOp.Intrinsic(OpRegistry.NBT_TAG_TO_SCALED_INT,
                                List.of(leaf, scaleExpr, Expr.Const.ofBool(hasScale)), -1, line));
                    }
                    Expr pathObj = buildDynamicPathObjExpr(dynPath, ctx);
                    if (pathObj == null) yield null;
                    yield List.of(new IrOp.Intrinsic(OpRegistry.NBT_APPLY_PATH_READ,
                            List.of(Expr.Const.ofInt(0), nsObj, pathObj, scaleExpr, Expr.Const.ofBool(hasScale)),
                            -1, line));
                }
                yield null;
            }
            case "remove" -> {
                if (nodes.size() != 5) yield null;
                CompiledPath staticPath = liftNbtPathArg(st, nodes.get(4), ctx);
                if (staticNs != null && staticPath != null) {
                    yield List.of(storageOp(staticNs, staticPath, StorageOpKind.REMOVE, NbtValueExpr.NONE, Expr.Const.ofDouble(1.0), line));
                }
                Expr nsObj = liftResourceIdObjArg(st, nodes.get(3), false, ctx);
                LiftedNbtPath dynPath = liftDynamicNbtPath(st, nodes.get(4), ctx);
                if (nsObj == null || dynPath == null) yield null;
                if (dynPath.isSimpleKeyIndexChain() && dynPath.segmentCount() >= 1) {
                    Expr lastKey = extractFieldKeyAt(dynPath, dynPath.segmentCount() - 1, ctx);
                    if (lastKey != null) {
                        Expr root = new Expr.Query(OpRegistry.NBT_STORAGE_ROOT, List.of(nsObj));
                        Expr parent = buildSimpleNavPrefixExpr(root, dynPath, dynPath.segmentCount() - 1, ctx);
                        yield List.of(new IrOp.Intrinsic(OpRegistry.NBT_STORAGE_REMOVE_KEY,
                                List.of(nsObj, parent, lastKey), -1, line));
                    }
                }
                Expr pathObj = buildDynamicPathObjExpr(dynPath, ctx);
                if (pathObj == null) yield null;
                yield List.of(new IrOp.Intrinsic(OpRegistry.NBT_APPLY_PATH_MODIFY,
                        List.of(Expr.Const.ofInt(0), nsObj, pathObj,
                                Expr.Const.ofInt(StorageOpKind.REMOVE.ordinal()), Expr.ZERO_INT,
                                new Expr.Const(null, ValueType.OBJECT)),
                        -1, line));
            }
            case "merge" -> {
                if (nodes.size() != 5) yield null;
                NbtValueExpr val = liftNbtValueArg(st, nodes.get(4), ctx);
                if (val == null) yield null;
                if (staticNs != null) {
                    yield List.of(storageOp(staticNs, CompiledPath.ROOT, StorageOpKind.MERGE, val, Expr.Const.ofDouble(1.0), line));
                }
                Expr nsObj = liftResourceIdObjArg(st, nodes.get(3), false, ctx);
                if (nsObj == null) yield null;
                Expr valObj = nbtValueToSingleTagExpr(val, ctx);
                if (valObj == null) yield null;
                yield List.of(new IrOp.Intrinsic(OpRegistry.NBT_APPLY_PATH_MODIFY,
                        List.of(Expr.Const.ofInt(0), nsObj, Expr.Const.ofObj(CompiledPath.ROOT),
                                Expr.Const.ofInt(StorageOpKind.MERGE.ordinal()), Expr.ZERO_INT, valObj),
                        -1, line));
            }
            case "modify" -> {
                if (nodes.size() < 7) yield null;
                CompiledPath staticPath = liftNbtPathArg(st, nodes.get(4), ctx);
                ModifySpec mod = liftModifySpec(st, 5, ctx);
                if (mod == null) yield null;
                if (staticNs != null && staticPath != null) {
                    Expr scaleOrIdx;
                    if (mod.kind() == StorageOpKind.INSERT) {
                        scaleOrIdx = (mod.insertIdx() instanceof Expr.Const c)
                                ? Expr.Const.ofDouble(c.asInt())
                                : new Expr.Unary(Expr.UnaryOp.TO_DOUBLE, mod.insertIdx(), ValueType.DOUBLE);
                    } else {
                        scaleOrIdx = Expr.Const.ofDouble(1.0);
                    }
                    yield List.of(storageOp(staticNs, staticPath, mod.kind(), mod.source(), scaleOrIdx, line));
                }
                Expr nsObj = liftResourceIdObjArg(st, nodes.get(3), false, ctx);
                LiftedNbtPath dynPath = liftDynamicNbtPath(st, nodes.get(4), ctx);
                if (nsObj == null || dynPath == null) yield null;
                if (mod.kind() != StorageOpKind.SET && mayProduceMultipleTags(mod.source())) {
                    yield null;
                }
                Expr srcValObj = nbtValueToSingleTagExpr(mod.source(), ctx);
                if (srcValObj == null) yield null;
                if (mod.kind() == StorageOpKind.SET && dynPath.isSimpleKeyIndexChain() && dynPath.segmentCount() == 1) {
                    Expr singleKey = extractFieldKeyAt(dynPath, 0, ctx);
                    if (singleKey != null) {
                        Expr root = new Expr.Query(OpRegistry.NBT_STORAGE_ROOT, List.of(nsObj));
                        yield List.of(new IrOp.Intrinsic(OpRegistry.NBT_STORAGE_PUT_KEY,
                                List.of(nsObj, root, singleKey, srcValObj), -1, line));
                    }
                }
                Expr pathObj = buildDynamicPathObjExpr(dynPath, ctx);
                if (pathObj == null) yield null;
                yield List.of(new IrOp.Intrinsic(OpRegistry.NBT_APPLY_PATH_MODIFY,
                        List.of(Expr.Const.ofInt(0), nsObj, pathObj,
                                Expr.Const.ofInt(mod.kind().ordinal()), mod.insertIdx(), srcValObj),
                        -1, line));
            }
            default -> null;
        };
    }

    private <S> List<IrOp> liftDataEntity(StageView<S> st, String action, int line, boolean insideCaptureResult, LiftCtx<S> ctx) {
        List<ParsedCommandNode<S>> nodes = st.nodes();
        EntityRef ref = liftEntityRefArg(st, nodes.get(3), ctx);
        Expr dynTargetObj = ref == null ? liftEntityTargetObjArg(st, nodes.get(3), ctx) : null;
        if (ref == null && dynTargetObj == null) return null;
        Expr targetObj = ref != null ? Expr.Const.ofObj(ref) : dynTargetObj;

        return switch (action) {
            case "get" -> {
                if (nodes.size() == 4) {
                    if (ref != null) {
                        yield List.of(new IrOp.Intrinsic(OpRegistry.ENTITY_DATA_GET,
                                List.of(Expr.Const.ofObj(ref), Expr.Const.ofObj(CompiledPath.ROOT),
                                        Expr.FALSE, Expr.Const.ofDouble(1.0)), -1, line));
                    }
                    yield List.of(new IrOp.Intrinsic(OpRegistry.NBT_APPLY_PATH_READ,
                            List.of(Expr.Const.ofInt(1), targetObj, Expr.Const.ofObj(CompiledPath.ROOT),
                                    Expr.Const.ofDouble(1.0), Expr.FALSE), -1, line));
                }
                if (nodes.size() == 5 || nodes.size() == 6) {
                    boolean hasScale = nodes.size() == 6;
                    Expr scaleExpr = hasScale ? liftDoubleArg(st, nodes.get(5), ctx) : Expr.Const.ofDouble(1.0);
                    if (scaleExpr == null) yield null;
                    CompiledPath staticPath = liftNbtPathArg(st, nodes.get(4), ctx);
                    if (ref != null && staticPath != null) {
                        if (!staticPath.hasDynamicSegments()) {
                            EntityFieldId field = EntityFieldId.fromNbtPath(staticPath.rawPath());
                            boolean eligibleFastRead = field != null
                                    && (isDirectScalarEntityField(field) || (!hasScale && isDirectListLengthEntityField(field)));
                            if (eligibleFastRead) {
                                yield List.of(new IrOp.Intrinsic(OpRegistry.ENTITY_FIELD_READ,
                                        List.of(Expr.Const.ofObj(ref), Expr.Const.ofObj(field), scaleExpr),
                                        localSeq.getAndIncrement(), line));
                            }
                        }
                        yield List.of(new IrOp.Intrinsic(OpRegistry.ENTITY_DATA_GET,
                                List.of(Expr.Const.ofObj(ref), Expr.Const.ofObj(staticPath),
                                        Expr.Const.ofBool(hasScale), scaleExpr), -1, line));
                    }
                    LiftedNbtPath dynPath = liftDynamicNbtPath(st, nodes.get(4), ctx);
                    if (dynPath == null) yield null;
                    if (ref instanceof EntityRef.Self && dynPath.isSimpleKeyIndexChain()) {
                        Expr root = new Expr.Query(OpRegistry.NBT_ENTITY_ROOT,
                                List.of(new Expr.Load(StateLoc.CTX_EXECUTOR, ValueType.ENTITY)));
                        Expr leaf = buildSimpleNavExpr(root, dynPath, ctx);
                        yield List.of(new IrOp.Intrinsic(OpRegistry.NBT_TAG_TO_SCALED_INT,
                                List.of(leaf, scaleExpr, Expr.Const.ofBool(hasScale)), -1, line));
                    }
                    if (dynTargetObj != null && dynPath.isSimpleKeyIndexChain()) {
                        Expr entExpr = new Expr.Query(OpRegistry.ENTITY_RESOLVE_DYN, List.of(dynTargetObj));
                        Expr root = new Expr.Query(OpRegistry.NBT_ENTITY_ROOT, List.of(entExpr));
                        Expr leaf = buildSimpleNavExpr(root, dynPath, ctx);
                        yield List.of(new IrOp.Intrinsic(OpRegistry.NBT_TAG_TO_SCALED_INT,
                                List.of(leaf, scaleExpr, Expr.Const.ofBool(hasScale)), -1, line));
                    }
                    Expr pathObj = buildDynamicPathObjExpr(dynPath, ctx);
                    if (pathObj == null) yield null;
                    yield List.of(new IrOp.Intrinsic(OpRegistry.NBT_APPLY_PATH_READ,
                            List.of(Expr.Const.ofInt(1), targetObj, pathObj, scaleExpr, Expr.Const.ofBool(hasScale)),
                            -1, line));
                }
                yield null;
            }
            case "remove" -> {
                if (nodes.size() != 5) yield null;
                CompiledPath staticPath = liftNbtPathArg(st, nodes.get(4), ctx);
                if (ref != null && staticPath != null) {
                    yield List.of(new IrOp.Intrinsic(OpRegistry.ENTITY_DATA_REMOVE,
                            List.of(Expr.Const.ofObj(ref), Expr.Const.ofObj(staticPath)), -1, line));
                }
                LiftedNbtPath dynPath = liftDynamicNbtPath(st, nodes.get(4), ctx);
                if (dynPath == null) yield null;
                Expr pathObj = buildDynamicPathObjExpr(dynPath, ctx);
                if (pathObj == null) yield null;
                yield List.of(new IrOp.Intrinsic(OpRegistry.NBT_APPLY_PATH_MODIFY,
                        List.of(Expr.Const.ofInt(1), targetObj, pathObj,
                                Expr.Const.ofInt(StorageOpKind.REMOVE.ordinal()), Expr.ZERO_INT,
                                new Expr.Const(null, ValueType.OBJECT)), -1, line));
            }
            case "merge" -> {
                if (nodes.size() != 5) yield null;
                NbtValueExpr val = liftNbtValueArg(st, nodes.get(4), ctx);
                if (val == null) yield null;
                if (ref != null) {
                    List<IrOp> directWrites = liftEntityMergeCompound(ref, val, ctx, line, insideCaptureResult);
                    if (directWrites != null && !directWrites.isEmpty()) yield directWrites;
                    yield List.of(new IrOp.Intrinsic(OpRegistry.ENTITY_DATA_MODIFY,
                            List.of(Expr.Const.ofObj(ref), Expr.Const.ofObj(CompiledPath.ROOT),
                                    Expr.Const.ofInt(StorageOpKind.MERGE.ordinal()), Expr.ZERO_INT,
                                    Expr.Const.ofObj(val)), -1, line));
                }
                Expr valObj = nbtValueToSingleTagExpr(val, ctx);
                if (valObj == null) yield null;
                yield List.of(new IrOp.Intrinsic(OpRegistry.NBT_APPLY_PATH_MODIFY,
                        List.of(Expr.Const.ofInt(1), targetObj, Expr.Const.ofObj(CompiledPath.ROOT),
                                Expr.Const.ofInt(StorageOpKind.MERGE.ordinal()), Expr.ZERO_INT, valObj), -1, line));
            }
            case "modify" -> {
                if (nodes.size() < 7) yield null;
                ModifySpec mod = liftModifySpec(st, 5, ctx);
                if (mod == null) yield null;
                CompiledPath staticPath = liftNbtPathArg(st, nodes.get(4), ctx);
                if (ref != null && staticPath != null) {
                    // `data modify entity <target> {} merge value <compound>` === `data merge entity`!
                    if (!staticPath.hasDynamicSegments() && "{}".equals(staticPath.rawPath()) && mod.kind() == StorageOpKind.MERGE) {
                        List<IrOp> directWrites = liftEntityMergeCompound(ref, mod.source(), ctx, line, insideCaptureResult);
                        if (directWrites != null && !directWrites.isEmpty()) yield directWrites;
                    }
                    // Direct EntityFieldId fast-path for `set` (enables LoopFusionPass + EntityBatchingPass zero-NBT writes!)
                    if (!staticPath.hasDynamicSegments()) {
                        EntityFieldId field = EntityFieldId.fromNbtPath(staticPath.rawPath());
                        if (mod.kind() == StorageOpKind.SET && isDirectWritableEntityField(staticPath.rawPath(), field)) {
                            Expr valExpr = liftDirectEntityFieldSource(field, mod.source(), ctx);
                            if (valExpr != null) {
                                yield List.of(
                                        new IrOp.WriteState(new StateLoc.EntityField(ref, field), valExpr, true, line),
                                        new IrOp.Intrinsic(OpRegistry.ENTITY_SYNC, List.of(Expr.Const.ofObj(ref)), -1, line)
                                );
                            }
                        }
                    }
                    yield List.of(new IrOp.Intrinsic(OpRegistry.ENTITY_DATA_MODIFY,
                            List.of(Expr.Const.ofObj(ref), Expr.Const.ofObj(staticPath),
                                    Expr.Const.ofInt(mod.kind().ordinal()), mod.insertIdx(),
                                    Expr.Const.ofObj(mod.source())), -1, line));
                }
                LiftedNbtPath dynPath = liftDynamicNbtPath(st, nodes.get(4), ctx);
                if (dynPath == null) yield null;
                if (mod.kind() != StorageOpKind.SET && mayProduceMultipleTags(mod.source())) {
                    yield null;
                }
                Expr srcValObj = nbtValueToSingleTagExpr(mod.source(), ctx);
                if (srcValObj == null) yield null;
                Expr pathObj = buildDynamicPathObjExpr(dynPath, ctx);
                if (pathObj == null) yield null;
                yield List.of(new IrOp.Intrinsic(OpRegistry.NBT_APPLY_PATH_MODIFY,
                        List.of(Expr.Const.ofInt(1), targetObj, pathObj,
                                Expr.Const.ofInt(mod.kind().ordinal()), mod.insertIdx(), srcValObj), -1, line));
            }
            default -> null;
        };
    }

    private static boolean isDirectWritableEntityField(String rawPath, EntityFieldId field) {
        if (field == null) return false;
        // Partial `transformation.translation` sub-path must stay on ENTITY_DATA_MODIFY to preserve rotation/scale.
        if ("transformation.translation".equals(rawPath)) return false;
        return switch (field) {
            case DISPLAY_TRANSFORMATION, DISPLAY_INTERPOLATION, DISPLAY_START_INTERPOLATION,
                 DISPLAY_VIEW_RANGE, DISPLAY_BRIGHTNESS,
                 POS_XYZ, POS_X, POS_Y, POS_Z,
                 ROT_YP, ROT_YAW, ROT_PITCH,
                 MOTION_XYZ, MOTION_X, MOTION_Y, MOTION_Z,
                 HEALTH, ABSORPTION,
                 NO_GRAVITY, INVULNERABLE, SILENT, GLOWING, ON_FIRE,
                 CUSTOM_NAME_VISIBLE, ON_GROUND, AIR, FALL_DISTANCE,
                 NO_AI, TAGS -> true;
            default -> false;
        };
    }

    private <S> List<IrOp> liftEntityMergeCompound(EntityRef ref, NbtValueExpr expr, LiftCtx<S> ctx, int line, boolean insideCaptureResult) {
        List<Map.Entry<EntityFieldId, Expr>> pairs = new ArrayList<>();
        if (expr instanceof NbtValueExpr.Literal lit && lit.value() instanceof NbtValue.NbtCompound cmp) {
            NbtValue.NbtCompound residual = new NbtValue.NbtCompound();
            for (var e : cmp.entries().entrySet()) {
                EntityFieldId field = EntityFieldId.fromNbtPath(e.getKey());
                if (isDirectWritableEntityField(e.getKey(), field)) {
                    pairs.add(Map.entry(field, nbtValueToFieldExpr(field, e.getValue())));
                } else {
                    residual.put(e.getKey(), e.getValue());
                }
            }
            if (!residual.entries().isEmpty()) {
                pairs.add(Map.entry(EntityFieldId.CUSTOM_MERGE, Expr.Const.ofNbt(residual)));
            }
        } else if (expr instanceof NbtValueExpr.MacroTemplateCompound cmp) {
            if (cmp.hasDynamicKeys()) {
                return null;
            }
            NbtValue.NbtCompound residualLit = new NbtValue.NbtCompound();
            Map<String, NbtValueExpr> residualMacro = new LinkedHashMap<>();
            boolean hasMacroResidual = false;
            for (var e : cmp.entries().entrySet()) {
                EntityFieldId field = EntityFieldId.fromNbtPath(e.getKey());
                if (isDirectWritableEntityField(e.getKey(), field)) {
                    Expr v = nbtExprToFieldExpr(field, e.getValue(), ctx);
                    if (v == null) return null;
                    pairs.add(Map.entry(field, v));
                } else if (e.getValue() instanceof NbtValueExpr.Literal lit) {
                    residualLit.put(e.getKey(), lit.value());
                    residualMacro.put(e.getKey(), e.getValue());
                } else {
                    hasMacroResidual = true;
                    residualMacro.put(e.getKey(), e.getValue());
                }
            }
            if (!residualMacro.isEmpty()) {
                if (hasMacroResidual) {
                    pairs.add(Map.entry(EntityFieldId.CUSTOM_MERGE,
                            new Expr.NbtTemplate(new NbtValueExpr.MacroTemplateCompound(residualMacro))));
                } else {
                    pairs.add(Map.entry(EntityFieldId.CUSTOM_MERGE, Expr.Const.ofNbt(residualLit)));
                }
            }
        } else {
            return null;
        }
        if (pairs.isEmpty()) return null;
        if (insideCaptureResult) {
            // Inside `execute store` / `return run`, multi-field merge must stay a single ENTITY_DATA_MODIFY(MERGE)
            // so exactly ONE StoreCommit fires with exact Vanilla "any field changed?" semantics!
            if (pairs.size() > 1) return null;
            var sole = pairs.get(0);
            return List.of(
                    new IrOp.WriteState(new StateLoc.EntityField(ref, sole.getKey()), sole.getValue(), true, line),
                    new IrOp.Intrinsic(OpRegistry.ENTITY_SYNC, List.of(Expr.Const.ofObj(ref)), -1, line)
            );
        }

        if (!(ref instanceof EntityRef.Self)) {
            int eLocal = localSeq.getAndIncrement();
            EntityRef localRef = new EntityRef.EntityLocal(eLocal, false);
            List<IrOp> inner = new ArrayList<>(pairs.size() * 2);
            for (int idx = 0; idx < pairs.size(); idx++) {
                var p = pairs.get(idx);
                inner.add(new IrOp.WriteState(new StateLoc.EntityField(localRef, p.getKey()), p.getValue(), idx == 0, line));
                inner.add(new IrOp.Intrinsic(OpRegistry.ENTITY_LOCAL_SYNC,
                        List.of(new Expr.Load(new StateLoc.Local(eLocal, ValueType.ENTITY), ValueType.ENTITY)), -1, line));
            }
            IrOp resolve = new IrOp.Intrinsic(OpRegistry.RESOLVE_ENTITY, List.of(Expr.Const.ofObj(ref)), eLocal, line);
            Expr notNull = new Expr.Unary(Expr.UnaryOp.NOT_NULL,
                    new Expr.Load(new StateLoc.Local(eLocal, ValueType.ENTITY), ValueType.ENTITY), ValueType.BOOL);
            return List.of(resolve, new IrOp.If(notNull, new Region(inner), Region.EMPTY, false, line));
        }

        List<IrOp> ops = new ArrayList<>(pairs.size() * 2);
        for (int idx = 0; idx < pairs.size(); idx++) {
            var p = pairs.get(idx);
            ops.add(new IrOp.WriteState(new StateLoc.EntityField(EntityRef.SELF, p.getKey()), p.getValue(), idx == 0, line));
            ops.add(new IrOp.Intrinsic(OpRegistry.ENTITY_SYNC, List.of(Expr.Const.ofObj(EntityRef.SELF)), -1, line));
        }
        return ops;
    }

    private <S> Expr liftDirectEntityFieldSource(EntityFieldId field, NbtValueExpr source, LiftCtx<S> ctx) {
        if (source instanceof NbtValueExpr.FromStorage fs) {
            return new Expr.Load(new StateLoc.Storage(fs.ns(), fs.path()), ValueType.NBT);
        }
        if (source instanceof NbtValueExpr.FromEntity fe) {
            return new Expr.NbtTemplate(fe);
        }
        return nbtExprToFieldExpr(field, source, ctx);
    }

    private <S> Expr nbtExprToFieldExpr(EntityFieldId field, NbtValueExpr expr, LiftCtx<S> ctx) {
        if (expr instanceof NbtValueExpr.Literal lit) {
            return nbtValueToFieldExpr(field, lit.value());
        }
        if (expr instanceof NbtValueExpr.MacroParam mp) {
            recordParamType(ctx, mp.paramName(), fieldParamType(field));
            return new Expr.MacroArg(mp.paramName(), field.valueType());
        }
        if (expr instanceof NbtValueExpr.MacroTemplateList ml) {
            if (ml.elements().size() == 3 && (field == EntityFieldId.POS_XYZ || field == EntityFieldId.MOTION_XYZ)) {
                Expr vx = nbtExprToFieldExpr(EntityFieldId.POS_X, ml.elements().get(0), ctx);
                Expr vy = nbtExprToFieldExpr(EntityFieldId.POS_Y, ml.elements().get(1), ctx);
                Expr vz = nbtExprToFieldExpr(EntityFieldId.POS_Z, ml.elements().get(2), ctx);
                if (vx != null && vy != null && vz != null) {
                    return new Expr.Vec3(vx, vy, vz);
                }
            }
            return new Expr.NbtTemplate(ml);
        }
        if (expr instanceof NbtValueExpr.MacroTemplateCompound mc) {
            return new Expr.NbtTemplate(mc);
        }
        if (expr instanceof NbtValueExpr.MacroTemplateTypedArray ta) {
            return new Expr.NbtTemplate(ta);
        }
        return null;
    }

    private static Expr nbtValueToFieldExpr(EntityFieldId field, NbtValue v) {
        return switch (field) {
            case NO_GRAVITY, INVULNERABLE, SILENT, GLOWING, CUSTOM_NAME_VISIBLE, ON_GROUND, NO_AI ->
                    Expr.Const.ofBool(v.asBoolean());
            case DISPLAY_BRIGHTNESS ->
                    (v instanceof NbtValue.NbtCompound) ? Expr.Const.ofNbt(v) : Expr.Const.ofInt(v.asInt());
            case DISPLAY_INTERPOLATION, DISPLAY_START_INTERPOLATION,
                 ON_FIRE, AIR, SELECTED_ITEM_SLOT ->
                    Expr.Const.ofInt(v.asInt());
            case POS_X, POS_Y, POS_Z, MOTION_X, MOTION_Y, MOTION_Z,
                 HEALTH, ABSORPTION, DISPLAY_VIEW_RANGE, ROT_YAW, ROT_PITCH, FALL_DISTANCE ->
                    Expr.Const.ofDouble(v.asDouble());
            case POS_XYZ, MOTION_XYZ -> {
                if (v instanceof NbtValue.NbtList l && l.size() == 3) {
                    yield Expr.Const.ofVec3(l.get(0).asDouble(), l.get(1).asDouble(), l.get(2).asDouble());
                }
                yield Expr.Const.ofNbt(v);
            }
            case ROT_YP -> {
                if (v instanceof NbtValue.NbtList l && l.size() == 2) {
                    yield Expr.Const.ofVec2((float) l.get(0).asDouble(), (float) l.get(1).asDouble());
                }
                yield Expr.Const.ofNbt(v);
            }
            default -> Expr.Const.ofNbt(v);
        };
    }

    private static MacroParamSchema.MacroParamType fieldParamType(EntityFieldId field) {
        return switch (field) {
            case POS_X, POS_Y, POS_Z, MOTION_X, MOTION_Y, MOTION_Z -> MacroParamSchema.MacroParamType.DOUBLE;
            case ROT_YAW, ROT_PITCH, HEALTH, ABSORPTION, DISPLAY_VIEW_RANGE, FALL_DISTANCE -> MacroParamSchema.MacroParamType.FLOAT;
            case DISPLAY_INTERPOLATION, DISPLAY_START_INTERPOLATION, DISPLAY_BRIGHTNESS,
                 ON_FIRE, AIR, SELECTED_ITEM_SLOT -> MacroParamSchema.MacroParamType.INT;
            default -> MacroParamSchema.MacroParamType.NBT;
        };
    }

    private <S> List<IrOp> liftDataBlock(StageView<S> st, String action, int line, LiftCtx<S> ctx) {
        List<ParsedCommandNode<S>> nodes = st.nodes();
        CoordExpr pos = liftCoordArg(st, nodes.get(3), ctx);
        if (pos == null) return null;
        Expr[] xyz = coordToExprs(pos);

        return switch (action) {
            case "get" -> {
                if (nodes.size() == 4) {
                    yield List.of(new IrOp.Intrinsic(OpRegistry.BLOCK_DATA_GET,
                            List.of(xyz[0], xyz[1], xyz[2], Expr.Const.ofObj(CompiledPath.ROOT),
                                    Expr.FALSE, Expr.Const.ofDouble(1.0)), -1, line));
                }
                if (nodes.size() == 5 || nodes.size() == 6) {
                    boolean hasScale = nodes.size() == 6;
                    Expr scaleExpr = hasScale ? liftDoubleArg(st, nodes.get(5), ctx) : Expr.Const.ofDouble(1.0);
                    if (scaleExpr == null) yield null;
                    CompiledPath staticPath = unpackStaticNbtPath(st, nodes.get(4), ctx);
                    if (staticPath != null) {
                        yield List.of(new IrOp.Intrinsic(OpRegistry.BLOCK_DATA_GET,
                                List.of(xyz[0], xyz[1], xyz[2], Expr.Const.ofObj(staticPath),
                                        Expr.Const.ofBool(hasScale), scaleExpr), -1, line));
                    }
                    LiftedNbtPath dynPath = liftDynamicNbtPath(st, nodes.get(4), ctx);
                    if (dynPath == null) yield null;
                    if (dynPath.isSimpleKeyIndexChain()) {
                        Expr root = new Expr.Query(OpRegistry.NBT_BLOCK_ROOT, List.of(xyz[0], xyz[1], xyz[2]));
                        Expr leaf = buildSimpleNavExpr(root, dynPath, ctx);
                        yield List.of(new IrOp.Intrinsic(OpRegistry.NBT_TAG_TO_SCALED_INT,
                                List.of(leaf, scaleExpr, Expr.Const.ofBool(hasScale)), -1, line));
                    }
                    Expr pathObj = buildDynamicPathObjExpr(dynPath, ctx);
                    if (pathObj == null) yield null;
                    yield List.of(new IrOp.Intrinsic(OpRegistry.NBT_APPLY_PATH_READ,
                            List.of(Expr.Const.ofInt(2), new Expr.Vec3(xyz[0], xyz[1], xyz[2]), pathObj,
                                    scaleExpr, Expr.Const.ofBool(hasScale)), -1, line));
                }
                yield null;
            }
            case "remove" -> {
                if (nodes.size() != 5) yield null;
                CompiledPath staticPath = unpackStaticNbtPath(st, nodes.get(4), ctx);
                if (staticPath != null) {
                    yield List.of(new IrOp.Intrinsic(OpRegistry.BLOCK_DATA_REMOVE,
                            List.of(xyz[0], xyz[1], xyz[2], Expr.Const.ofObj(staticPath)), -1, line));
                }
                LiftedNbtPath dynPath = liftDynamicNbtPath(st, nodes.get(4), ctx);
                if (dynPath == null) yield null;
                Expr pathObj = buildDynamicPathObjExpr(dynPath, ctx);
                if (pathObj == null) yield null;
                yield List.of(new IrOp.Intrinsic(OpRegistry.NBT_APPLY_PATH_MODIFY,
                        List.of(Expr.Const.ofInt(2), new Expr.Vec3(xyz[0], xyz[1], xyz[2]), pathObj,
                                Expr.Const.ofInt(StorageOpKind.REMOVE.ordinal()), Expr.ZERO_INT,
                                new Expr.Const(null, ValueType.OBJECT)), -1, line));
            }
            case "merge" -> {
                if (nodes.size() != 5) yield null;
                NbtValueExpr val = liftNbtValueArg(st, nodes.get(4), ctx);
                if (val == null) yield null;
                yield List.of(new IrOp.Intrinsic(OpRegistry.BLOCK_DATA_MODIFY,
                        List.of(xyz[0], xyz[1], xyz[2], Expr.Const.ofObj(CompiledPath.ROOT),
                                Expr.Const.ofInt(StorageOpKind.MERGE.ordinal()), Expr.ZERO_INT,
                                Expr.Const.ofObj(val)), -1, line));
            }
            case "modify" -> {
                if (nodes.size() < 7) yield null;
                ModifySpec mod = liftModifySpec(st, 5, ctx);
                if (mod == null) yield null;
                CompiledPath staticPath = unpackStaticNbtPath(st, nodes.get(4), ctx);
                if (staticPath != null) {
                    yield List.of(new IrOp.Intrinsic(OpRegistry.BLOCK_DATA_MODIFY,
                            List.of(xyz[0], xyz[1], xyz[2], Expr.Const.ofObj(staticPath),
                                    Expr.Const.ofInt(mod.kind().ordinal()), mod.insertIdx(),
                                    Expr.Const.ofObj(mod.source())), -1, line));
                }
                LiftedNbtPath dynPath = liftDynamicNbtPath(st, nodes.get(4), ctx);
                if (dynPath == null) yield null;
                if (mod.kind() != StorageOpKind.SET && mayProduceMultipleTags(mod.source())) {
                    yield null;
                }
                Expr srcValObj = nbtValueToSingleTagExpr(mod.source(), ctx);
                if (srcValObj == null) yield null;
                Expr pathObj = buildDynamicPathObjExpr(dynPath, ctx);
                if (pathObj == null) yield null;
                yield List.of(new IrOp.Intrinsic(OpRegistry.NBT_APPLY_PATH_MODIFY,
                        List.of(Expr.Const.ofInt(2), new Expr.Vec3(xyz[0], xyz[1], xyz[2]), pathObj,
                                Expr.Const.ofInt(mod.kind().ordinal()), mod.insertIdx(), srcValObj), -1, line));
            }
            default -> null;
        };
    }

    private record ModifySpec(StorageOpKind kind, Expr insertIdx, NbtValueExpr source) {}

    private <S> ModifySpec liftModifySpec(StageView<S> st, int opIdx, LiftCtx<S> ctx) {
        List<ParsedCommandNode<S>> nodes = st.nodes();
        String opLit = literalAt(nodes, opIdx);
        if (opLit == null) return null;
        Expr insertIdx = Expr.ZERO_INT;
        int srcModeIdx;
        StorageOpKind kind;
        switch (opLit) {
            case "set" -> { kind = StorageOpKind.SET; srcModeIdx = opIdx + 1; }
            case "append" -> { kind = StorageOpKind.APPEND; srcModeIdx = opIdx + 1; }
            case "prepend" -> { kind = StorageOpKind.PREPEND; srcModeIdx = opIdx + 1; }
            case "merge" -> { kind = StorageOpKind.MERGE; srcModeIdx = opIdx + 1; }
            case "insert" -> {
                if (opIdx + 2 >= nodes.size()) return null;
                Expr idxExpr = liftIntArg(st, nodes.get(opIdx + 1), ctx);
                if (idxExpr == null) return null;
                kind = StorageOpKind.INSERT;
                insertIdx = idxExpr;
                srcModeIdx = opIdx + 2;
            }
            default -> { return null; }
        }
        String srcMode = literalAt(nodes, srcModeIdx);
        if (srcMode == null) return null;
        if ("value".equals(srcMode)) {
            if (nodes.size() != srcModeIdx + 2) return null;
            NbtValueExpr v = liftNbtValueArg(st, nodes.get(srcModeIdx + 1), ctx);
            return v == null ? null : new ModifySpec(kind, insertIdx, v);
        }
        if ("from".equals(srcMode)) {
            DataSourceRef src = liftDataSourceRef(st, srcModeIdx + 1, ctx);
            if (src == null || src.nextIdx() != nodes.size()) return null;
            return new ModifySpec(kind, insertIdx, src.expr());
        }
        if ("string".equals(srcMode)) {
            DataSourceRef src = liftDataSourceRef(st, srcModeIdx + 1, ctx);
            if (src == null) return null;
            int rem = nodes.size() - src.nextIdx();
            if (rem == 0) {
                return new ModifySpec(kind, insertIdx, new NbtValueExpr.StringSlice(src.expr(), null, null));
            }
            if (rem == 1) {
                Expr start = liftIntArg(st, nodes.get(src.nextIdx()), ctx);
                return start == null ? null : new ModifySpec(kind, insertIdx, new NbtValueExpr.StringSlice(src.expr(), start, null));
            }
            if (rem == 2) {
                Expr start = liftIntArg(st, nodes.get(src.nextIdx()), ctx);
                Expr end = liftIntArg(st, nodes.get(src.nextIdx() + 1), ctx);
                return (start == null || end == null) ? null
                        : new ModifySpec(kind, insertIdx, new NbtValueExpr.StringSlice(src.expr(), start, end));
            }
        }
        return null;
    }

    private record DataSourceRef(NbtValueExpr expr, int nextIdx) {}

    private <S> DataSourceRef liftDataSourceRef(StageView<S> st, int idx, LiftCtx<S> ctx) {
        List<ParsedCommandNode<S>> nodes = st.nodes();
        if (idx + 1 >= nodes.size()) return null;
        String kind = literalAt(nodes, idx);
        if (kind == null) return null;

        NbtValueExpr base;
        int afterTarget = idx + 2;
        CompiledPath path = CompiledPath.ROOT;
        int nextIdx = afterTarget;

        // Check if an optional path argument follows target (before any trailing int slice indices)
        if (afterTarget < nodes.size()) {
            CompiledPath maybePath = "block".equals(kind)
                    ? unpackStaticNbtPath(st, nodes.get(afterTarget), ctx)
                    : liftNbtPathArg(st, nodes.get(afterTarget), ctx);
            if (maybePath != null) {
                path = maybePath;
                nextIdx = afterTarget + 1;
            }
        }

        return switch (kind) {
            case "storage" -> {
                ResourceId ns = unpackStaticResourceId(st, nodes.get(idx + 1), ctx);
                yield ns == null ? null : new DataSourceRef(new NbtValueExpr.FromStorage(ns, path), nextIdx);
            }
            case "entity" -> {
                EntityRef ref = liftEntityRefArg(st, nodes.get(idx + 1), ctx);
                yield ref == null ? null : new DataSourceRef(new NbtValueExpr.FromEntity(ref, path), nextIdx);
            }
            case "block" -> {
                CoordExpr pos = liftCoordArg(st, nodes.get(idx + 1), ctx);
                yield (pos == null || pos.isPureLocal() || pos.usesMacro())
                        ? null : new DataSourceRef(new NbtValueExpr.FromBlock(pos, path), nextIdx);
            }
            default -> null;
        };
    }

    private <S> List<IrOp> liftFunctionCall(StageView<S> st, LiftCtx<S> ctx) {
        List<ParsedCommandNode<S>> nodes = st.nodes();
        if (nodes.size() < 2) return null;
        McArgUnpacker.ResourceRef ref = unpackStaticResourceOrTag(st, nodes.get(1), ctx);
        int csId = callSiteSeq.getAndIncrement();
        int line = ctx.line();

        if (ref != null) {
            // Static target: preserve exact static Callee.Direct / Tag / ParamMacro / TagMacro fast paths!
            if (nodes.size() == 2) {
                Callee callee = ref.isTag() ? new Callee.Tag(ref.id()) : new Callee.Direct(ref.id());
                return List.of(new IrOp.Call(callee, List.of(), csId, line));
            }
            // `function <name> <compound>` (static compound OR dynamic inline MacroTemplateCompound!)
            if (nodes.size() == 3 && !isLiteral(nodes.get(2), "with")) {
                NbtValue nbt = unpackStaticNbt(st, nodes.get(2), ctx);
                if (nbt instanceof NbtValue.NbtCompound cmp) {
                    List<String> argNames = new ArrayList<>(cmp.entries().size());
                    List<Expr> argVals = new ArrayList<>(cmp.entries().size());
                    for (var e : cmp.entries().entrySet()) {
                        argNames.add(e.getKey());
                        argVals.add(literalNbtToArgExpr(e.getValue()));
                    }
                    Callee callee = ref.isTag()
                            ? new Callee.TagMacro(ref.id(), argNames, null, null, null, null, null, null)
                            : new Callee.ParamMacro(ref.id(), argNames, null, null, null, null);
                    return List.of(new IrOp.Call(callee, argVals, csId, line));
                }
                NbtValueExpr valExpr = liftNbtValueArg(st, nodes.get(2), ctx);
                if (valExpr instanceof NbtValueExpr.MacroTemplateCompound mtc) {
                    if (mtc.hasDynamicKeys()) {
                        Object targetConst = ref.isTag() ? ("#" + ref.id()) : ref.id();
                        Expr resolved = new Expr.Query(OpRegistry.FN_RESOLVE, List.of(Expr.Const.ofObj(targetConst)));
                        return List.of(new IrOp.Intrinsic(OpRegistry.FN_INVOKE_RESOLVED,
                                List.of(resolved, new Expr.NbtTemplate(mtc)), -1, line));
                    }
                    List<String> argNames = new ArrayList<>(mtc.entries().size());
                    List<Expr> argVals = new ArrayList<>(mtc.entries().size());
                    for (var e : mtc.entries().entrySet()) {
                        Expr entryArg = nbtExprToCallArgExpr(e.getValue(), ctx);
                        if (entryArg == null) return null;
                        argNames.add(e.getKey());
                        argVals.add(entryArg);
                    }
                    Callee callee = ref.isTag()
                            ? new Callee.TagMacro(ref.id(), argNames, null, null, null, null, null, null)
                            : new Callee.ParamMacro(ref.id(), argNames, null, null, null, null);
                    return List.of(new IrOp.Call(callee, argVals, csId, line));
                }
                if (valExpr instanceof NbtValueExpr.MacroParam mp) {
                    Object targetConst = ref.isTag() ? ("#" + ref.id()) : ref.id();
                    Expr resolved = new Expr.Query(OpRegistry.FN_RESOLVE, List.of(Expr.Const.ofObj(targetConst)));
                    Expr cmpArg = new Expr.MacroArg(canonicalHoleName(mp.paramName(), ctx), ValueType.OBJECT);
                    return List.of(new IrOp.Intrinsic(OpRegistry.FN_INVOKE_RESOLVED, List.of(resolved, cmpArg), -1, line));
                }
                return null;
            }
            // `function <name> with (storage|entity|block) <src> [<path>]`
            if (nodes.size() >= 5 && nodes.size() <= 6 && isLiteral(nodes.get(2), "with")) {
                String srcKind = literalAt(nodes, 3);
                if (srcKind == null) return null;
                CompiledPath path = CompiledPath.ROOT;
                if (nodes.size() == 6) {
                    path = "block".equals(srcKind)
                            ? unpackStaticNbtPath(st, nodes.get(5), ctx)
                            : liftNbtPathArg(st, nodes.get(5), ctx);
                    if (path == null) return null;
                }
                if ("storage".equals(srcKind)) {
                    ResourceId ns = unpackStaticResourceId(st, nodes.get(4), ctx);
                    if (ns == null) return null;
                    Callee callee = ref.isTag()
                            ? new Callee.TagMacro(ref.id(), List.of(), ns, path, null, null, null, null)
                            : new Callee.ParamMacro(ref.id(), List.of(), ns, path, null, null);
                    return List.of(new IrOp.Call(callee, List.of(), csId, line));
                }
                if ("entity".equals(srcKind)) {
                    EntityRef ent = liftEntityRefArg(st, nodes.get(4), ctx);
                    if (ent == null) return null;
                    Callee callee = ref.isTag()
                            ? new Callee.TagMacro(ref.id(), List.of(), null, null, ent, path, null, null)
                            : new Callee.ParamMacro(ref.id(), List.of(), null, null, ent, path);
                    return List.of(new IrOp.Call(callee, List.of(), csId, line));
                }
                if ("block".equals(srcKind) && ref.isTag()) {
                    CoordExpr pos = liftCoordArg(st, nodes.get(4), ctx);
                    if (pos == null || pos.isPureLocal() || pos.usesMacro()) return null;
                    return List.of(new IrOp.Call(
                            new Callee.TagMacro(ref.id(), List.of(), null, null, null, null, pos, path),
                            List.of(), csId, line));
                }
            }
            return null;
        }

        // Dynamic target (`$function ns:$(fn)`, `$function $(ns):$(fn)`, `$function $(fn) [{...}]`)
        Expr targetObj = liftResourceIdObjArg(st, nodes.get(1), true, ctx);
        if (targetObj == null) return null;
        Expr resolvedFn = new Expr.Query(OpRegistry.FN_RESOLVE, List.of(targetObj));
        if (nodes.size() == 2) {
            return List.of(new IrOp.Intrinsic(OpRegistry.FN_INVOKE_RESOLVED,
                    List.of(resolvedFn, new Expr.Const(null, ValueType.OBJECT)), -1, line));
        }
        if (nodes.size() == 3 && !isLiteral(nodes.get(2), "with")) {
            NbtValueExpr valExpr = liftNbtValueArg(st, nodes.get(2), ctx);
            Expr cmpArg = nbtExprToCompoundArgExpr(valExpr, ctx);
            if (cmpArg == null) return null;
            return List.of(new IrOp.Intrinsic(OpRegistry.FN_INVOKE_RESOLVED,
                    List.of(resolvedFn, cmpArg), -1, line));
        }
        return null;
    }

    private <S> List<IrOp> liftReturn(StageView<S> st, LiftCtx<S> ctx) {
        List<ParsedCommandNode<S>> nodes = st.nodes();
        if (nodes.size() != 2) return null;
        if (isLiteral(nodes.get(1), "fail")) {
            return List.of(new IrOp.Return(null, true, false, Region.EMPTY, ctx.line()));
        }
        Expr val = liftIntArg(st, nodes.get(1), ctx);
        if (val == null) return null;
        return List.of(new IrOp.Return(val, false, false, Region.EMPTY, ctx.line()));
    }

    private <S> List<IrOp> liftTimeQuery(StageView<S> st, LiftCtx<S> ctx) {
        List<ParsedCommandNode<S>> nodes = st.nodes();
        if (nodes.size() != 3 || !isLiteral(nodes.get(1), "query")) return null;
        String sub = literalAt(nodes, 2);
        if (sub == null) return null;
        int kind = switch (sub) {
            case "daytime" -> 0;
            case "gametime" -> 1;
            case "day" -> 2;
            default -> -1;
        };
        if (kind < 0) return null;
        return List.of(new IrOp.Intrinsic(OpRegistry.WORLD_TIME_QUERY, List.of(Expr.Const.ofInt(kind)), -1, ctx.line()));
    }

    private <S> List<IrOp> liftRandom(StageView<S> st, LiftCtx<S> ctx) {
        List<ParsedCommandNode<S>> nodes = st.nodes();
        if (nodes.size() < 3 || nodes.size() > 4) return null;
        String sub = literalAt(nodes, 1);
        if (!"value".equals(sub) && !"roll".equals(sub)) return null;

        Expr minExpr;
        Expr maxExpr;
        boolean hasMin;
        boolean hasMax;
        ScoreRange staticRange = unpackStaticIntRange(st, nodes.get(2), ctx);
        if (staticRange != null) {
            hasMin = staticRange.min() != null;
            hasMax = staticRange.max() != null;
            minExpr = Expr.Const.ofInt(hasMin ? staticRange.min() : Integer.MIN_VALUE);
            maxExpr = Expr.Const.ofInt(hasMax ? staticRange.max() : Integer.MAX_VALUE);
        } else {
            String rangeArgName = argNameOf(nodes.get(2));
            SpineStageView.DynamicScoreRangeSlot rangeSlot =
                    rangeArgName != null ? st.dynamicScoreRange(rangeArgName) : null;
            if (rangeSlot == null) return null;
            hasMin = rangeSlot.hasMin();
            hasMax = rangeSlot.hasMax();
            minExpr = hasMin ? canonicalizeExpr(rangeSlot.minExpr(), ctx) : Expr.Const.ofInt(Integer.MIN_VALUE);
            maxExpr = hasMax ? canonicalizeExpr(rangeSlot.maxExpr(), ctx) : Expr.Const.ofInt(Integer.MAX_VALUE);
        }

        Expr seqExpr = Expr.Const.ofString("");
        if (nodes.size() == 4) {
            ResourceId rid = unpackStaticResourceId(st, nodes.get(3), ctx);
            if (rid != null) {
                seqExpr = Expr.Const.ofString(rid.toString());
            } else {
                Expr dynSeq = liftResourceIdObjArg(st, nodes.get(3), false, ctx);
                if (dynSeq == null) return null;
                seqExpr = dynSeq;
            }
        }
        return List.of(new IrOp.Intrinsic(OpRegistry.WORLD_RANDOM,
                List.of(minExpr, maxExpr, Expr.Const.ofBool(hasMin), Expr.Const.ofBool(hasMax),
                        seqExpr, Expr.Const.ofBool("roll".equals(sub))),
                -1, ctx.line()));
    }

    private <S> List<IrOp> liftItemReplaceEntity(StageView<S> st, boolean selfNonPlayer, LiftCtx<S> ctx) {
        List<ParsedCommandNode<S>> nodes = st.nodes();
        if (nodes.size() < 7 || nodes.size() > 8) return null;
        if (!isLiteral(nodes.get(1), "replace") || !isLiteral(nodes.get(2), "entity")
                || !isLiteral(nodes.get(5), "with")) {
            return null;
        }
        SelectorPlan sel = unpackStaticSelector(st, nodes.get(3), ctx);
        if (sel == null) return null;
        if (!isStaticArgNode(st, nodes.get(4)) || !isStaticArgNode(st, nodes.get(6))) return null;
        String slotSpec = st.sliceOf(nodes.get(4));
        String itemSpec = st.sliceOf(nodes.get(6));
        if (slotSpec.isEmpty() || itemSpec.isEmpty()) return null;
        Expr countExpr = Expr.Const.ofInt(1);
        boolean dynamicCount = false;
        if (nodes.size() == 8) {
            countExpr = liftIntArg(st, nodes.get(7), ctx);
            if (countExpr == null) return null;
            if (countExpr instanceof Expr.Const c) {
                if (c.asInt() < 1) return null;
            } else {
                dynamicCount = true;
            }
        }
        EntityRef ref = EntityRef.fromSelector(sel);
        boolean nonPlayer = ref instanceof EntityRef.Self
                ? selfNonPlayer
                : !com.mcfjit.ir.analysis.EffectAnalyzer.canBePlayer(ref);
        return List.of(new IrOp.Intrinsic(OpRegistry.ITEM_ENTITY_OP,
                List.of(Expr.Const.ofObj(ref), Expr.Const.ofBool(nonPlayer), Expr.Const.ofInt(0),
                        Expr.Const.ofString(slotSpec), Expr.Const.ofString(itemSpec),
                        countExpr, Expr.Const.ofString(dynamicCount ? "" : sliceStageRaw(st))),
                -1, ctx.line()));
    }

    // ---- Fail-Closed Fallback Construction ----

    private <S> IrOp makeWholeChainFallback(
            LiftCtx<S> ctx,
            List<CommandContext<S>> plainStages
    ) {
        OperandEffectDeriver.DerivedEffect derived =
                OperandEffectDeriver.deriveForPlain(plainStages, ctx.rawCommand(), ctx.unpacker(), false);
        VanillaCommandPayload payload =
                VanillaCommandPayload.forPlain(ctx.originalUnboundAction(), ctx.topChainOrTemplate(), ctx.rawCommand());
        return new IrOp.Intrinsic(
                FrontendOps.VANILLA_ACTION,
                List.of(Expr.Const.ofObj(payload),
                        Expr.Const.ofBool(derived.invalidatesBlockCache()),
                        Expr.Const.ofObj(derived.summary())),
                -1, ctx.line());
    }

    /**
     * Bridges an unlifted stabilized Packrat {@link SpineStageView} suffix (single leaf or
     * multi-stage redirect/execute suffix) into {@link FrontendOps#VANILLA_ACTION} (when frozen)
     * or {@link FrontendOps#TEMPLATE_ACTION} backed by {@link ParameterizedChainBlueprint} (when
     * dynamic holes are present) — zero re-parsing and zero full-line string assembly.
     */
    private <S> IrOp makeSpineSuffixFallback(
            List<StageView<S>> stages,
            int startIdx,
            boolean selfNonPlayer,
            LiftCtx<S> ctx
    ) {
        if (startIdx < 0 || startIdx >= stages.size()) {
            return null;
        }
        List<SpineStageView<S>> suffix = new ArrayList<>(stages.size() - startIdx);
        for (int i = startIdx; i < stages.size(); i++) {
            SpineStageView<S> sv = stages.get(i).spineStageViewOrNull();
            if (sv == null) {
                return null;
            }
            suffix.add(sv);
        }
        // Single frozen static leaf -> preserve ultra-fast zero-overhead VANILLA_ACTION path!
        if (suffix.size() == 1) {
            SpineStageView<S> only = suffix.getFirst();
            CommandContext<S> frozenCtx = only.frozenLeafContextOrNull();
            if (frozenCtx != null && frozenCtx.getCommand() != null && only.dynamicArgSlots().isEmpty()) {
                ContextChain<S> leafChain = new ContextChain<>(List.of(), frozenCtx);
                String leafRaw = sliceStageRange(frozenCtx.getInput(), frozenCtx.getRange());
                OperandEffectDeriver.DerivedEffect derived =
                        OperandEffectDeriver.deriveForPlain(List.of(frozenCtx), leafRaw, ctx.unpacker(), selfNonPlayer);
                VanillaCommandPayload payload = VanillaCommandPayload.forPlain(null, leafChain, leafRaw);
                return new IrOp.Intrinsic(FrontendOps.VANILLA_ACTION,
                        List.of(Expr.Const.ofObj(payload),
                                Expr.Const.ofBool(derived.invalidatesBlockCache()),
                                Expr.Const.ofObj(derived.summary())),
                        -1, ctx.line());
            }
        }
        ParameterizedChainBlueprint<S> blueprint =
                ParameterizedChainBlueprint.tryCreate(suffix, ctx.blueprintPromotedHoles());
        if (blueprint == null) {
            return null;
        }
        OperandEffectDeriver.DerivedEffect derived = OperandEffectDeriver.deriveForSpineSuffix(
                suffix, blueprint.trimmedSampleInput(), ctx.unpacker(), selfNonPlayer);
        return new IrOp.Intrinsic(
                FrontendOps.TEMPLATE_ACTION,
                List.of(Expr.Const.ofObj(blueprint),
                        Expr.Const.ofBool(derived.invalidatesBlockCache()),
                        Expr.Const.ofObj(derived.summary())),
                -1, ctx.line());
    }

    private <S> IrOp makeLeafStageFallback(StageView<S> leafStage, boolean selfNonPlayer, LiftCtx<S> ctx) {
        CommandContext<S> frozenSpineCtx = leafStage.frozenSpineLeafContextOrNull();
        if (frozenSpineCtx != null && frozenSpineCtx.getCommand() != null) {
            ContextChain<S> leafChain = new ContextChain<>(List.of(), frozenSpineCtx);
            String leafRaw = sliceStageRange(frozenSpineCtx.getInput(), frozenSpineCtx.getRange());
            OperandEffectDeriver.DerivedEffect derived =
                    OperandEffectDeriver.deriveForPlain(List.of(frozenSpineCtx), leafRaw, ctx.unpacker(), selfNonPlayer);
            VanillaCommandPayload payload = VanillaCommandPayload.forPlain(null, leafChain, leafRaw);
            return new IrOp.Intrinsic(FrontendOps.VANILLA_ACTION,
                    List.of(Expr.Const.ofObj(payload),
                            Expr.Const.ofBool(derived.invalidatesBlockCache()),
                            Expr.Const.ofObj(derived.summary())),
                    -1, ctx.line());
        }
        if (leafStage.isTemplate()) {
            return null;
        } else {
            CommandContext<S> cc = leafStage.plainContextOrNull();
            if (cc == null || cc.getCommand() == null) return null;
            ContextChain<S> leafChain = new ContextChain<>(List.of(), cc);
            String leafRaw = sliceStageRange(cc.getInput(), cc.getRange());
            OperandEffectDeriver.DerivedEffect derived =
                    OperandEffectDeriver.deriveForPlain(List.of(cc), leafRaw, ctx.unpacker(), selfNonPlayer);
            VanillaCommandPayload payload = VanillaCommandPayload.forPlain(null, leafChain, leafRaw);
            return new IrOp.Intrinsic(FrontendOps.VANILLA_ACTION,
                    List.of(Expr.Const.ofObj(payload),
                            Expr.Const.ofBool(derived.invalidatesBlockCache()),
                            Expr.Const.ofObj(derived.summary())),
                    -1, ctx.line());
        }
    }

    // ---- Execute Context Helper Builders ----

    private FrameWrapper buildAtWrapper(SelectorPlan sel, int line) {
        if (sel.isSelfOnly()) {
            Expr selfEnt = new Expr.Load(StateLoc.CTX_EXECUTOR, ValueType.ENTITY);
            Expr selfLvl = new Expr.Query(OpRegistry.ENTITY_LEVEL, List.of(selfEnt));
            return body -> {
                Expr notNull = new Expr.Unary(Expr.UnaryOp.NOT_NULL, selfEnt, ValueType.BOOL);
                Region wrapped = wrapCtxWrites(
                        List.of(StateLoc.CTX_X, StateLoc.CTX_Y, StateLoc.CTX_Z, StateLoc.CTX_YAW, StateLoc.CTX_PITCH, StateLoc.CTX_DIM),
                        List.of(
                                new Expr.Load(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.POS_X), ValueType.DOUBLE),
                                new Expr.Load(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.POS_Y), ValueType.DOUBLE),
                                new Expr.Load(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.POS_Z), ValueType.DOUBLE),
                                new Expr.Load(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.ROT_YAW), ValueType.FLOAT),
                                new Expr.Load(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.ROT_PITCH), ValueType.FLOAT),
                                selfLvl
                        ), body, line);
                return Region.of(new IrOp.If(notNull, wrapped, Region.EMPTY, false, line));
            };
        }
        int eLocal = localSeq.getAndIncrement();
        EntityRef eRef = new EntityRef.EntityLocal(eLocal, false);
        Expr entLvl = new Expr.Query(OpRegistry.ENTITY_LEVEL,
                List.of(new Expr.Load(new StateLoc.Local(eLocal, ValueType.ENTITY), ValueType.ENTITY)));
        if (sel.isSingleEntity()) {
            return body -> {
                Region guarded = wrapCtxWrites(
                        List.of(StateLoc.CTX_X, StateLoc.CTX_Y, StateLoc.CTX_Z, StateLoc.CTX_YAW, StateLoc.CTX_PITCH, StateLoc.CTX_DIM),
                        List.of(
                                new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.POS_X), ValueType.DOUBLE),
                                new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.POS_Y), ValueType.DOUBLE),
                                new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.POS_Z), ValueType.DOUBLE),
                                new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.ROT_YAW), ValueType.FLOAT),
                                new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.ROT_PITCH), ValueType.FLOAT),
                                entLvl
                        ), body, line);
                IrOp resolve = new IrOp.Intrinsic(OpRegistry.RESOLVE_ENTITY,
                        List.of(Expr.Const.ofObj(new EntityRef.SingleSelector(sel))), eLocal, line);
                Expr notNull = new Expr.Unary(Expr.UnaryOp.NOT_NULL,
                        new Expr.Load(new StateLoc.Local(eLocal, ValueType.ENTITY), ValueType.ENTITY), ValueType.BOOL);
                return Region.of(resolve, new IrOp.If(notNull, guarded, Region.EMPTY, false, line));
            };
        }
        return body -> {
            Region iterBody = wrapCtxWrites(
                    List.of(StateLoc.CTX_X, StateLoc.CTX_Y, StateLoc.CTX_Z, StateLoc.CTX_YAW, StateLoc.CTX_PITCH, StateLoc.CTX_DIM),
                    List.of(
                            new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.POS_X), ValueType.DOUBLE),
                            new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.POS_Y), ValueType.DOUBLE),
                            new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.POS_Z), ValueType.DOUBLE),
                            new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.ROT_YAW), ValueType.FLOAT),
                            new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.ROT_PITCH), ValueType.FLOAT),
                            entLvl
                    ), body, line);
            return Region.of(new IrOp.ForEachEntity(sel, null, eLocal, iterBody, line));
        };
    }

    private FrameWrapper buildPositionedAsWrapper(SelectorPlan sel, int line) {
        if (sel.isSelfOnly()) {
            Expr selfEnt = new Expr.Load(StateLoc.CTX_EXECUTOR, ValueType.ENTITY);
            return body -> {
                Expr notNull = new Expr.Unary(Expr.UnaryOp.NOT_NULL, selfEnt, ValueType.BOOL);
                Region wrapped = wrapCtxWrites(
                        List.of(StateLoc.CTX_X, StateLoc.CTX_Y, StateLoc.CTX_Z),
                        List.of(
                                new Expr.Load(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.POS_X), ValueType.DOUBLE),
                                new Expr.Load(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.POS_Y), ValueType.DOUBLE),
                                new Expr.Load(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.POS_Z), ValueType.DOUBLE)
                        ), body, line);
                return Region.of(new IrOp.If(notNull, wrapped, Region.EMPTY, false, line));
            };
        }
        int eLocal = localSeq.getAndIncrement();
        EntityRef eRef = new EntityRef.EntityLocal(eLocal, false);
        if (sel.isSingleEntity()) {
            return body -> {
                Region guarded = wrapCtxWrites(
                        List.of(StateLoc.CTX_X, StateLoc.CTX_Y, StateLoc.CTX_Z),
                        List.of(
                                new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.POS_X), ValueType.DOUBLE),
                                new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.POS_Y), ValueType.DOUBLE),
                                new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.POS_Z), ValueType.DOUBLE)
                        ), body, line);
                IrOp resolve = new IrOp.Intrinsic(OpRegistry.RESOLVE_ENTITY,
                        List.of(Expr.Const.ofObj(new EntityRef.SingleSelector(sel))), eLocal, line);
                Expr notNull = new Expr.Unary(Expr.UnaryOp.NOT_NULL,
                        new Expr.Load(new StateLoc.Local(eLocal, ValueType.ENTITY), ValueType.ENTITY), ValueType.BOOL);
                return Region.of(resolve, new IrOp.If(notNull, guarded, Region.EMPTY, false, line));
            };
        }
        return body -> {
            Region iterBody = wrapCtxWrites(
                    List.of(StateLoc.CTX_X, StateLoc.CTX_Y, StateLoc.CTX_Z),
                    List.of(
                            new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.POS_X), ValueType.DOUBLE),
                            new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.POS_Y), ValueType.DOUBLE),
                            new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.POS_Z), ValueType.DOUBLE)
                    ), body, line);
            return Region.of(new IrOp.ForEachEntity(sel, null, eLocal, iterBody, line));
        };
    }

    private FrameWrapper buildRotatedAsWrapper(SelectorPlan sel, int line) {
        if (sel.isSelfOnly()) {
            Expr selfEnt = new Expr.Load(StateLoc.CTX_EXECUTOR, ValueType.ENTITY);
            return body -> {
                Expr notNull = new Expr.Unary(Expr.UnaryOp.NOT_NULL, selfEnt, ValueType.BOOL);
                Region wrapped = wrapCtxWrites(
                        List.of(StateLoc.CTX_YAW, StateLoc.CTX_PITCH),
                        List.of(
                                new Expr.Load(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.ROT_YAW), ValueType.FLOAT),
                                new Expr.Load(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.ROT_PITCH), ValueType.FLOAT)
                        ), body, line);
                return Region.of(new IrOp.If(notNull, wrapped, Region.EMPTY, false, line));
            };
        }
        int eLocal = localSeq.getAndIncrement();
        EntityRef eRef = new EntityRef.EntityLocal(eLocal, false);
        if (sel.isSingleEntity()) {
            return body -> {
                Region guarded = wrapCtxWrites(
                        List.of(StateLoc.CTX_YAW, StateLoc.CTX_PITCH),
                        List.of(
                                new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.ROT_YAW), ValueType.FLOAT),
                                new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.ROT_PITCH), ValueType.FLOAT)
                        ), body, line);
                IrOp resolve = new IrOp.Intrinsic(OpRegistry.RESOLVE_ENTITY,
                        List.of(Expr.Const.ofObj(new EntityRef.SingleSelector(sel))), eLocal, line);
                Expr notNull = new Expr.Unary(Expr.UnaryOp.NOT_NULL,
                        new Expr.Load(new StateLoc.Local(eLocal, ValueType.ENTITY), ValueType.ENTITY), ValueType.BOOL);
                return Region.of(resolve, new IrOp.If(notNull, guarded, Region.EMPTY, false, line));
            };
        }
        return body -> {
            Region iterBody = wrapCtxWrites(
                    List.of(StateLoc.CTX_YAW, StateLoc.CTX_PITCH),
                    List.of(
                            new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.ROT_YAW), ValueType.FLOAT),
                            new Expr.Load(new StateLoc.EntityField(eRef, EntityFieldId.ROT_PITCH), ValueType.FLOAT)
                    ), body, line);
            return Region.of(new IrOp.ForEachEntity(sel, null, eLocal, iterBody, line));
        };
    }

    private FrameWrapper buildFacingEntityWrapper(SelectorPlan sel, int targetAnchor, int line) {
        Expr selfAnchorExpr = new Expr.Load(StateLoc.CTX_ANCHOR, ValueType.INT);
        if (sel.isSelfOnly()) {
            Expr selfEnt = new Expr.Load(StateLoc.CTX_EXECUTOR, ValueType.ENTITY);
            Expr yawExpr = new Expr.Query(OpRegistry.FACING_ENTITY_YAW,
                    List.of(selfAnchorExpr, selfEnt, Expr.Const.ofInt(targetAnchor)));
            Expr pitchExpr = new Expr.Query(OpRegistry.FACING_ENTITY_PITCH,
                    List.of(selfAnchorExpr, selfEnt, Expr.Const.ofInt(targetAnchor)));
            return body -> {
                Expr notNull = new Expr.Unary(Expr.UnaryOp.NOT_NULL, selfEnt, ValueType.BOOL);
                Region rotBody = wrapCtxWrites(List.of(StateLoc.CTX_YAW, StateLoc.CTX_PITCH),
                        List.of(yawExpr, pitchExpr), body, line);
                return Region.of(new IrOp.If(notNull, rotBody, Region.EMPTY, false, line));
            };
        }
        int eLocal = localSeq.getAndIncrement();
        Expr targetEnt = new Expr.Load(new StateLoc.Local(eLocal, ValueType.ENTITY), ValueType.ENTITY);
        Expr yawExpr = new Expr.Query(OpRegistry.FACING_ENTITY_YAW,
                List.of(selfAnchorExpr, targetEnt, Expr.Const.ofInt(targetAnchor)));
        Expr pitchExpr = new Expr.Query(OpRegistry.FACING_ENTITY_PITCH,
                List.of(selfAnchorExpr, targetEnt, Expr.Const.ofInt(targetAnchor)));
        if (sel.isSingleEntity()) {
            return body -> {
                Region guarded = wrapCtxWrites(List.of(StateLoc.CTX_YAW, StateLoc.CTX_PITCH),
                        List.of(yawExpr, pitchExpr), body, line);
                IrOp resolve = new IrOp.Intrinsic(OpRegistry.RESOLVE_ENTITY,
                        List.of(Expr.Const.ofObj(new EntityRef.SingleSelector(sel))), eLocal, line);
                Expr notNull = new Expr.Unary(Expr.UnaryOp.NOT_NULL, targetEnt, ValueType.BOOL);
                return Region.of(resolve, new IrOp.If(notNull, guarded, Region.EMPTY, false, line));
            };
        }
        return body -> {
            Region iterBody = wrapCtxWrites(List.of(StateLoc.CTX_YAW, StateLoc.CTX_PITCH),
                    List.of(yawExpr, pitchExpr), body, line);
            return Region.of(new IrOp.ForEachEntity(sel, null, eLocal, iterBody, line));
        };
    }

    private FrameWrapper buildFacingPosWrapper(CoordExpr coord, int line) {
        Expr[] xyz = coordToExprs(coord);
        Expr selfAnchorExpr = new Expr.Load(StateLoc.CTX_ANCHOR, ValueType.INT);
        if (coord.isPureLocal()) {
            int lx = localSeq.getAndIncrement();
            int ly = localSeq.getAndIncrement();
            int lz = localSeq.getAndIncrement();
            Expr tx = new Expr.Load(new StateLoc.Local(lx, ValueType.DOUBLE), ValueType.DOUBLE);
            Expr ty = new Expr.Load(new StateLoc.Local(ly, ValueType.DOUBLE), ValueType.DOUBLE);
            Expr tz = new Expr.Load(new StateLoc.Local(lz, ValueType.DOUBLE), ValueType.DOUBLE);
            Expr yawExpr = new Expr.Query(OpRegistry.FACING_POS_YAW, List.of(selfAnchorExpr, tx, ty, tz));
            Expr pitchExpr = new Expr.Query(OpRegistry.FACING_POS_PITCH, List.of(selfAnchorExpr, tx, ty, tz));
            return body -> {
                Region rotBody = wrapCtxWrites(List.of(StateLoc.CTX_YAW, StateLoc.CTX_PITCH),
                        List.of(yawExpr, pitchExpr), body, line);
                List<IrOp> all = new ArrayList<>(rotBody.ops().size() + 3);
                all.add(new IrOp.WriteState(new StateLoc.Local(lx, ValueType.DOUBLE), xyz[0], false, line));
                all.add(new IrOp.WriteState(new StateLoc.Local(ly, ValueType.DOUBLE), xyz[1], false, line));
                all.add(new IrOp.WriteState(new StateLoc.Local(lz, ValueType.DOUBLE), xyz[2], false, line));
                all.addAll(rotBody.ops());
                return new Region(all);
            };
        }
        Expr yawExpr = new Expr.Query(OpRegistry.FACING_POS_YAW, List.of(selfAnchorExpr, xyz[0], xyz[1], xyz[2]));
        Expr pitchExpr = new Expr.Query(OpRegistry.FACING_POS_PITCH, List.of(selfAnchorExpr, xyz[0], xyz[1], xyz[2]));
        return body -> wrapCtxWrites(List.of(StateLoc.CTX_YAW, StateLoc.CTX_PITCH),
                List.of(yawExpr, pitchExpr), body, line);
    }

    private Region wrapCtxWrites(List<StateLoc> ctxSlots, List<Expr> newValues, Region body, int line) {
        int n = ctxSlots.size();
        int[] saveLocals = new int[n];
        List<IrOp> ops = new ArrayList<>(n * 3 + body.ops().size());
        for (int k = 0; k < n; k++) {
            StateLoc slot = ctxSlots.get(k);
            int lid = localSeq.getAndIncrement();
            saveLocals[k] = lid;
            ops.add(IrOp.readState(slot, lid, slot.valueType(), line));
        }
        for (int k = 0; k < n; k++) {
            ops.add(new IrOp.WriteState(ctxSlots.get(k), newValues.get(k), false, line));
        }
        ops.addAll(body.ops());
        for (int k = n - 1; k >= 0; k--) {
            StateLoc slot = ctxSlots.get(k);
            ops.add(new IrOp.WriteState(slot,
                    new Expr.Load(new StateLoc.Local(saveLocals[k], slot.valueType()), slot.valueType()),
                    false, line));
        }
        return new Region(ops);
    }

    // ---- Argument Extraction & Lifting Helpers ----

    private static <S> List<CommandContext<S>> flattenContextChain(ContextChain<S> chain) {
        List<CommandContext<S>> list = new ArrayList<>();
        ContextChain<S> cur = chain;
        while (cur != null) {
            list.add(cur.getTopContext());
            cur = cur.nextStage();
        }
        return list;
    }

    private static <S> String literalAt(List<ParsedCommandNode<S>> nodes, int idx) {
        if (idx < 0 || idx >= nodes.size()) return null;
        return nodes.get(idx).getNode() instanceof LiteralCommandNode<S> lit ? lit.getLiteral() : null;
    }

    private static <S> boolean isLiteral(ParsedCommandNode<S> pn, String expected) {
        return pn.getNode() instanceof LiteralCommandNode<S> lit && expected.equals(lit.getLiteral());
    }

    private static <S> String argNameOf(ParsedCommandNode<S> pn) {
        return pn.getNode() instanceof ArgumentCommandNode<S, ?> arg ? arg.getName() : null;
    }

    private static <S> boolean isStaticArgNode(StageView<S> st, ParsedCommandNode<S> pn) {
        String name = argNameOf(pn);
        return name != null && st.isStaticArg(name);
    }

    private static <S> Object staticArgValue(StageView<S> st, ParsedCommandNode<S> pn) {
        String name = argNameOf(pn);
        return (name != null && st.isStaticArg(name)) ? st.staticArgValue(name) : null;
    }

    // ---- Uniform Argument Lifting Abstraction (Phase 1+ Value-Oriented Micro-Op SSA Foundation) ----

    /**
     * Uniform lifted argument representation decoupling compile-time constants from dynamic SSA
     * micro-op sequences so Phases 2–4 can lift any argument uniformly into
     * {@code (prefixOps, SSA Expr)}.
     *
     * @param prefixOps zero or more micro-ops that must execute before evaluating {@code expr}
     * @param expr      the SSA {@link Expr} representing the argument value
     * @param isConst   {@code true} iff {@code expr} is a compile-time constant with no prefix ops
     */
    public record LiftedArg(List<IrOp> prefixOps, Expr expr, boolean isConst) {
        public LiftedArg {
            prefixOps = (prefixOps == null || prefixOps.isEmpty()) ? List.of() : List.copyOf(prefixOps);
            Objects.requireNonNull(expr, "expr");
        }

        public static LiftedArg ofConst(Expr.Const constant) {
            return new LiftedArg(List.of(), Objects.requireNonNull(constant, "constant"), true);
        }

        public static LiftedArg ofConst(Object value, ValueType type) {
            return ofConst(new Expr.Const(value, type));
        }

        public static LiftedArg ofExpr(Expr expr) {
            Objects.requireNonNull(expr, "expr");
            return new LiftedArg(List.of(), expr, expr instanceof Expr.Const);
        }

        public static LiftedArg ofHole(SpineHoleSpec hole, ValueType valueType) {
            Objects.requireNonNull(hole, "hole");
            Objects.requireNonNull(valueType, "valueType");
            return new LiftedArg(List.of(), new Expr.MacroArg(hole.syntheticParamName(), valueType), false);
        }

        public static LiftedArg withPrefix(List<IrOp> prefixOps, Expr expr) {
            return new LiftedArg(prefixOps, expr, false);
        }

        public static LiftedArg withPrefix(IrOp prefixOp, Expr expr) {
            return new LiftedArg(List.of(Objects.requireNonNull(prefixOp, "prefixOp")), expr, false);
        }

        public void prependTo(List<IrOp> target) {
            if (!prefixOps.isEmpty()) {
                target.addAll(prefixOps);
            }
        }
    }

    /**
     * Uniformly lifts a dynamic hole on {@code st} (including {@link SpineHoleSpec.HoleKind#PARSED_VALUE})
     * into an SSA {@link Expr.MacroArg} of {@link ValueType#OBJECT}, or returns {@code null} if
     * {@code argName} is not a dynamic hole on {@code st}.
     */
    public static <S> Expr.MacroArg liftHoleAsObjectExpr(SpineStageView<S> st, String argName) {
        if (st == null || argName == null) {
            return null;
        }
        SpineHoleSpec hole = st.dynamicHole(argName);
        if (hole == null) {
            return null;
        }
        return new Expr.MacroArg(hole.syntheticParamName(), ValueType.OBJECT);
    }

    private static <S> SpineHoleSpec dynamicHoleOf(StageView<S> st, ParsedCommandNode<S> pn) {
        String name = argNameOf(pn);
        return name != null ? st.dynamicHole(name) : null;
    }

    private static <S> Expr.MacroArg liftHoleAsObjectExpr(StageView<S> st, ParsedCommandNode<S> pn, LiftCtx<S> ctx) {
        SpineHoleSpec hole = dynamicHoleOf(st, pn);
        if (hole == null) {
            return null;
        }
        recordParamType(ctx, hole.syntheticParamName(), hole.toMacroParamType());
        return new Expr.MacroArg(hole.syntheticParamName(), ValueType.OBJECT);
    }

    private static <S> String pureMacroVarName(StageView<S> st, ParsedCommandNode<S> pn) {
        SpineHoleSpec hole = dynamicHoleOf(st, pn);
        if (hole == null || hole.kind() == SpineHoleSpec.HoleKind.PARSED_VALUE) {
            return null;
        }
        return hole.syntheticParamName();
    }

    /**
     * Computes the strict intersection (narrowest shared constraint) of two {@link MacroParamSchema.MacroParamType}
     * requirements for the same macro parameter across commands, or returns {@code null} if the two types are
     * genuinely incompatible (in which case {@link #liftFunction} demotes the function to {@link FunctionKind#DYNAMIC_MACRO}).
     */
    public static MacroParamSchema.MacroParamType intersectParamType(
            MacroParamSchema.MacroParamType a,
            MacroParamSchema.MacroParamType b
    ) {
        if (a == null) return b;
        if (b == null) return a;
        if (a == b) return a;
        if (a == MacroParamSchema.MacroParamType.ANY) return b;
        if (b == MacroParamSchema.MacroParamType.ANY) return a;
        if (a == MacroParamSchema.MacroParamType.STRING) return b;
        if (b == MacroParamSchema.MacroParamType.STRING) return a;
        if (a == MacroParamSchema.MacroParamType.RESOURCE_ID || b == MacroParamSchema.MacroParamType.RESOURCE_ID) {
            return null;
        }
        if (a == MacroParamSchema.MacroParamType.NBT) return b;
        if (b == MacroParamSchema.MacroParamType.NBT) return a;
        if (a == MacroParamSchema.MacroParamType.INT || b == MacroParamSchema.MacroParamType.INT) {
            return MacroParamSchema.MacroParamType.INT;
        }
        return MacroParamSchema.MacroParamType.FLOAT;
    }

    private static void mergeParamType(
            Map<String, MacroParamSchema.MacroParamType> target,
            String varName,
            MacroParamSchema.MacroParamType type,
            boolean[] conflictFlag
    ) {
        if (varName == null || type == null) return;
        MacroParamSchema.MacroParamType prev = target.get(varName);
        if (prev == null) {
            target.put(varName, type);
            return;
        }
        MacroParamSchema.MacroParamType merged = intersectParamType(prev, type);
        if (merged != null) {
            target.put(varName, merged);
        } else {
            if (conflictFlag != null) conflictFlag[0] = true;
            target.put(varName, MacroParamSchema.MacroParamType.ANY);
        }
    }

    private static <S> void recordParamType(
            LiftCtx<S> ctx,
            String varName,
            MacroParamSchema.MacroParamType type
    ) {
        mergeParamType(ctx.paramTypes(), varName, type, ctx.paramTypeConflict());
    }

    private <S> Expr liftIntArg(StageView<S> st, ParsedCommandNode<S> pn, LiftCtx<S> ctx) {
        Object sv = staticArgValue(st, pn);
        if (sv instanceof Number n) {
            return Expr.Const.ofInt(n.intValue());
        }
        SpineHoleSpec hole = dynamicHoleOf(st, pn);
        if (hole != null && hole.kind() == SpineHoleSpec.HoleKind.INT) {
            recordParamType(ctx, hole.syntheticParamName(), MacroParamSchema.MacroParamType.INT);
            return new Expr.MacroArg(hole.syntheticParamName(), ValueType.INT);
        }
        return null;
    }

    private <S> Expr liftDoubleArg(StageView<S> st, ParsedCommandNode<S> pn, LiftCtx<S> ctx) {
        Object sv = staticArgValue(st, pn);
        if (sv instanceof Number n) {
            return Expr.Const.ofDouble(n.doubleValue());
        }
        SpineHoleSpec hole = dynamicHoleOf(st, pn);
        if (hole != null && hole.kind() == SpineHoleSpec.HoleKind.DOUBLE) {
            recordParamType(ctx, hole.syntheticParamName(), MacroParamSchema.MacroParamType.DOUBLE);
            return new Expr.MacroArg(hole.syntheticParamName(), ValueType.DOUBLE);
        }
        return null;
    }

    private <S> CoordExpr liftCoordArg(StageView<S> st, ParsedCommandNode<S> pn, LiftCtx<S> ctx) {
        Object sv = staticArgValue(st, pn);
        if (sv != null) {
            return ctx.unpacker().unpackCoordinates(sv);
        }
        String argName = argNameOf(pn);
        if (argName != null) {
            CoordExpr spineCoord = st.dynamicCoordExpr(argName);
            if (spineCoord != null) {
                recordCoordParamTypes(spineCoord, ctx);
                return spineCoord;
            }
        }
        return null;
    }

    private static <S> void recordCoordParamTypes(CoordExpr coord, LiftCtx<S> ctx) {
        if (coord.x().isMacro()) recordParamType(ctx, coord.x().macroParam(), MacroParamSchema.MacroParamType.DOUBLE);
        if (coord.y().isMacro()) recordParamType(ctx, coord.y().macroParam(), MacroParamSchema.MacroParamType.DOUBLE);
        if (coord.z().isMacro()) recordParamType(ctx, coord.z().macroParam(), MacroParamSchema.MacroParamType.DOUBLE);
    }

    private <S> RotExpr liftRotArg(StageView<S> st, ParsedCommandNode<S> pn, LiftCtx<S> ctx) {
        Object sv = staticArgValue(st, pn);
        if (sv != null) {
            return ctx.unpacker().unpackRotation(sv);
        }
        String argName = argNameOf(pn);
        if (argName != null) {
            RotExpr spineRot = st.dynamicRotExpr(argName);
            if (spineRot != null) {
                if (spineRot.yaw().isMacro()) {
                    recordParamType(ctx, spineRot.yaw().macroParam(), MacroParamSchema.MacroParamType.FLOAT);
                }
                if (spineRot.pitch().isMacro()) {
                    recordParamType(ctx, spineRot.pitch().macroParam(), MacroParamSchema.MacroParamType.FLOAT);
                }
                return spineRot;
            }
        }
        return null;
    }

    private <S> EntityRef liftEntityRefArg(StageView<S> st, ParsedCommandNode<S> pn, LiftCtx<S> ctx) {
        SelectorPlan sel = unpackStaticSelector(st, pn, ctx);
        if (sel != null) {
            return EntityRef.fromSelector(sel);
        }
        String varName = pureMacroVarName(st, pn);
        if (varName != null) {
            recordParamType(ctx, varName, MacroParamSchema.MacroParamType.STRING);
            return new EntityRef.MacroEntity(varName);
        }
        return null;
    }

    private <S> ScoreHolder liftScoreHolderArg(StageView<S> st, ParsedCommandNode<S> pn, LiftCtx<S> ctx) {
        ScoreHolder sh = unpackStaticScoreHolder(st, pn, ctx);
        if (sh != null) return sh;
        String varName = pureMacroVarName(st, pn);
        if (varName != null) {
            recordParamType(ctx, varName, MacroParamSchema.MacroParamType.STRING);
            return new ScoreHolder.MacroHolder(varName);
        }
        return null;
    }

    private <S> ScoreSlot liftScoreSlotArg(StageView<S> st, ScoreHolder holder, ParsedCommandNode<S> objNode, LiftCtx<S> ctx) {
        String staticObj = unpackStaticString(st, objNode);
        if (staticObj != null) {
            return makeSlot(holder, staticObj, ctx);
        }
        String objVar = pureMacroVarName(st, objNode);
        if (objVar != null) {
            recordParamType(ctx, objVar, MacroParamSchema.MacroParamType.STRING);
            return ScoreSlot.dynamicObjective(holder, objVar);
        }
        return null;
    }

    private <S> CompiledPath liftNbtPathArg(StageView<S> st, ParsedCommandNode<S> pn, LiftCtx<S> ctx) {
        return unpackStaticNbtPath(st, pn, ctx);
    }

    private <S> Object liftStorageTargetArg(StageView<S> st, ParsedCommandNode<S> pn, LiftCtx<S> ctx) {
        return unpackStaticResourceId(st, pn, ctx);
    }

    private <S> NbtValueExpr liftNbtValueArg(StageView<S> st, ParsedCommandNode<S> pn, LiftCtx<S> ctx) {
        NbtValue lit = unpackStaticNbt(st, pn, ctx);
        if (lit != null) {
            return new NbtValueExpr.Literal(lit);
        }
        String argName = argNameOf(pn);
        if (argName != null) {
            NbtValueExpr spineNbt = st.dynamicNbtExpr(argName);
            if (spineNbt != null) {
                NbtValueExpr canonical = canonicalizeNbtExpr(spineNbt, ctx);
                recordNbtExprParamTypes(canonical, ctx);
                return canonical;
            }
        }
        return null;
    }

    private static <S> NbtValueExpr canonicalizeNbtExpr(NbtValueExpr expr, LiftCtx<S> ctx) {
        if (expr instanceof NbtValueExpr.MacroParam mp) {
            String canon = canonicalHoleName(mp.paramName(), ctx);
            return canon.equals(mp.paramName()) ? mp : new NbtValueExpr.MacroParam(canon, mp.numericHint());
        }
        if (expr instanceof NbtValueExpr.MacroTemplateCompound cmp) {
            boolean changed = false;
            Map<String, NbtValueExpr> entries = new LinkedHashMap<>(cmp.entries().size());
            for (var e : cmp.entries().entrySet()) {
                NbtValueExpr mapped = canonicalizeNbtExpr(e.getValue(), ctx);
                if (mapped != e.getValue()) changed = true;
                entries.put(e.getKey(), mapped);
            }
            List<NbtValueExpr.DynamicEntry> dynEntries = new ArrayList<>(cmp.dynamicEntries().size());
            for (NbtValueExpr.DynamicEntry de : cmp.dynamicEntries()) {
                String canonKey = canonicalHoleName(de.keyParamName(), ctx);
                NbtValueExpr mappedVal = canonicalizeNbtExpr(de.value(), ctx);
                if (!canonKey.equals(de.keyParamName()) || mappedVal != de.value()) changed = true;
                dynEntries.add(new NbtValueExpr.DynamicEntry(canonKey, mappedVal));
            }
            return changed ? new NbtValueExpr.MacroTemplateCompound(entries, dynEntries) : cmp;
        }
        if (expr instanceof NbtValueExpr.MacroTemplateList list) {
            boolean changed = false;
            List<NbtValueExpr> elems = new ArrayList<>(list.elements().size());
            for (NbtValueExpr v : list.elements()) {
                NbtValueExpr mapped = canonicalizeNbtExpr(v, ctx);
                if (mapped != v) changed = true;
                elems.add(mapped);
            }
            return changed ? new NbtValueExpr.MacroTemplateList(elems) : list;
        }
        if (expr instanceof NbtValueExpr.MacroTemplateTypedArray arr) {
            boolean changed = false;
            List<NbtValueExpr> elems = new ArrayList<>(arr.elements().size());
            for (NbtValueExpr v : arr.elements()) {
                NbtValueExpr mapped = canonicalizeNbtExpr(v, ctx);
                if (mapped != v) changed = true;
                elems.add(mapped);
            }
            return changed ? new NbtValueExpr.MacroTemplateTypedArray(arr.kind(), elems) : arr;
        }
        return expr;
    }

    private static <S> void recordNbtExprParamTypes(NbtValueExpr expr, LiftCtx<S> ctx) {
        if (expr instanceof NbtValueExpr.MacroParam mp) {
            recordParamType(ctx, mp.paramName(), MacroParamSchema.MacroParamType.NBT);
        } else if (expr instanceof NbtValueExpr.MacroTemplateCompound cmp) {
            for (NbtValueExpr v : cmp.entries().values()) {
                recordNbtExprParamTypes(v, ctx);
            }
            for (NbtValueExpr.DynamicEntry de : cmp.dynamicEntries()) {
                recordParamType(ctx, de.keyParamName(), MacroParamSchema.MacroParamType.STRING);
                recordNbtExprParamTypes(de.value(), ctx);
            }
        } else if (expr instanceof NbtValueExpr.MacroTemplateList list) {
            for (NbtValueExpr v : list.elements()) {
                recordNbtExprParamTypes(v, ctx);
            }
        } else if (expr instanceof NbtValueExpr.MacroTemplateTypedArray arr) {
            for (NbtValueExpr v : arr.elements()) {
                recordNbtExprParamTypes(v, ctx);
            }
        }
    }

    private <S> SelectorPlan unpackStaticSelector(StageView<S> st, ParsedCommandNode<S> pn, LiftCtx<S> ctx) {
        Object sv = staticArgValue(st, pn);
        return sv != null ? ctx.unpacker().unpackEntitySelector(sv) : null;
    }

    private <S> ScoreHolder unpackStaticScoreHolder(StageView<S> st, ParsedCommandNode<S> pn, LiftCtx<S> ctx) {
        Object sv = staticArgValue(st, pn);
        return sv != null ? ctx.unpacker().unpackScoreHolders(sv) : null;
    }

    private <S> ScoreRange unpackStaticIntRange(StageView<S> st, ParsedCommandNode<S> pn, LiftCtx<S> ctx) {
        Object sv = staticArgValue(st, pn);
        return sv != null ? ctx.unpacker().unpackIntRange(sv) : null;
    }

    private <S> DoubleRange unpackStaticDoubleRange(StageView<S> st, ParsedCommandNode<S> pn, LiftCtx<S> ctx) {
        Object sv = staticArgValue(st, pn);
        return sv != null ? ctx.unpacker().unpackDoubleRange(sv) : null;
    }

    private <S> NbtValue unpackStaticNbt(StageView<S> st, ParsedCommandNode<S> pn, LiftCtx<S> ctx) {
        Object sv = staticArgValue(st, pn);
        return sv != null ? ctx.unpacker().unpackNbtTag(sv) : null;
    }

    private <S> CompiledPath unpackStaticNbtPath(StageView<S> st, ParsedCommandNode<S> pn, LiftCtx<S> ctx) {
        Object sv = staticArgValue(st, pn);
        return sv != null ? ctx.unpacker().unpackNbtPath(sv) : null;
    }

    private <S> BlockMatcher unpackStaticBlockMatcher(StageView<S> st, ParsedCommandNode<S> pn, LiftCtx<S> ctx) {
        Object sv = staticArgValue(st, pn);
        return sv != null ? ctx.unpacker().unpackBlockMatcher(sv) : null;
    }

    private <S> ResourceId unpackStaticResourceId(StageView<S> st, ParsedCommandNode<S> pn, LiftCtx<S> ctx) {
        Object sv = staticArgValue(st, pn);
        return sv != null ? ctx.unpacker().unpackResourceId(sv) : null;
    }

    private <S> McArgUnpacker.ResourceRef unpackStaticResourceOrTag(StageView<S> st, ParsedCommandNode<S> pn, LiftCtx<S> ctx) {
        Object sv = staticArgValue(st, pn);
        return sv != null ? ctx.unpacker().unpackResourceOrTag(sv) : null;
    }

    private <S> int unpackSwizzle(StageView<S> st, ParsedCommandNode<S> pn, LiftCtx<S> ctx) {
        Object sv = staticArgValue(st, pn);
        return sv != null ? ctx.unpacker().unpackSwizzle(sv) : -1;
    }

    private <S> ScoreArithKind unpackScoreOp(StageView<S> st, ParsedCommandNode<S> pn, LiftCtx<S> ctx) {
        Object sv = staticArgValue(st, pn);
        return sv != null ? ctx.unpacker().unpackScoreOp(sv) : null;
    }

    private <S> AnchorKind unpackAnchor(StageView<S> st, ParsedCommandNode<S> pn, LiftCtx<S> ctx) {
        String lit = literalAt(List.of(pn), 0);
        if (lit != null) {
            return ctx.unpacker().unpackAnchor(lit);
        }
        Object sv = staticArgValue(st, pn);
        return sv != null ? ctx.unpacker().unpackAnchor(sv) : null;
    }

    private <S> int unpackHeightmap(StageView<S> st, ParsedCommandNode<S> pn, LiftCtx<S> ctx) {
        String lit = literalAt(List.of(pn), 0);
        if (lit != null) {
            return ctx.unpacker().unpackHeightmapOrdinal(lit);
        }
        Object sv = staticArgValue(st, pn);
        return sv != null ? ctx.unpacker().unpackHeightmapOrdinal(sv) : -1;
    }

    private static <S> String unpackStaticString(StageView<S> st, ParsedCommandNode<S> pn) {
        Object sv = staticArgValue(st, pn);
        return sv instanceof String s ? s : null;
    }

    private static <S> Integer unpackStaticInt(StageView<S> st, ParsedCommandNode<S> pn) {
        Object sv = staticArgValue(st, pn);
        return sv instanceof Number n ? n.intValue() : null;
    }

    private static <S> Double unpackStaticDouble(StageView<S> st, ParsedCommandNode<S> pn) {
        Object sv = staticArgValue(st, pn);
        return sv instanceof Number n ? n.doubleValue() : null;
    }

    // ---- Shared IR Expression Helpers ----

    private static Expr[] coordToExprs(CoordExpr coord) {
        if (coord.isPureLocal()) {
            Expr lx = coordCompVal(coord.x());
            Expr ly = coordCompVal(coord.y());
            Expr lz = coordCompVal(coord.z());
            Expr yaw = new Expr.Load(StateLoc.CTX_YAW, ValueType.FLOAT);
            Expr pitch = new Expr.Load(StateLoc.CTX_PITCH, ValueType.FLOAT);
            Expr anchorOffset = new Expr.Query(OpRegistry.ANCHOR_EYE_OFFSET,
                    List.of(new Expr.Load(StateLoc.CTX_ANCHOR, ValueType.INT)));
            Expr baseY = Expr.add(new Expr.Load(StateLoc.CTX_Y, ValueType.DOUBLE), anchorOffset, ValueType.DOUBLE);
            return new Expr[]{
                    Expr.add(new Expr.Load(StateLoc.CTX_X, ValueType.DOUBLE), new Expr.LocalDir(0, yaw, pitch, lx, ly, lz), ValueType.DOUBLE),
                    Expr.add(baseY, new Expr.LocalDir(1, yaw, pitch, lx, ly, lz), ValueType.DOUBLE),
                    Expr.add(new Expr.Load(StateLoc.CTX_Z, ValueType.DOUBLE), new Expr.LocalDir(2, yaw, pitch, lx, ly, lz), ValueType.DOUBLE)
            };
        }
        return new Expr[]{
                coordAxisExpr(coord.x(), StateLoc.CTX_X),
                coordAxisExpr(coord.y(), StateLoc.CTX_Y),
                coordAxisExpr(coord.z(), StateLoc.CTX_Z)
        };
    }

    private static Expr coordAxisExpr(CoordExpr.CoordComponent c, StateLoc ctxSlot) {
        Expr val = coordCompVal(c);
        return c.kind() == CoordExpr.CoordKind.RELATIVE
                ? Expr.add(new Expr.Load(ctxSlot, ValueType.DOUBLE), val, ValueType.DOUBLE)
                : val;
    }

    private static Expr coordCompVal(CoordExpr.CoordComponent c) {
        return c.isMacro() ? new Expr.MacroArg(c.macroParam(), ValueType.DOUBLE) : Expr.Const.ofDouble(c.value());
    }

    private static Expr[] rotToExprs(RotExpr rot) {
        return new Expr[]{
                rotAxisExpr(rot.yaw(), StateLoc.CTX_YAW),
                rotAxisExpr(rot.pitch(), StateLoc.CTX_PITCH)
        };
    }

    private static Expr rotAxisExpr(RotExpr.RotComponent c, StateLoc ctxSlot) {
        Expr val = c.isMacro() ? new Expr.MacroArg(c.macroParam(), ValueType.FLOAT) : Expr.Const.ofFloat(c.value());
        return c.relative() ? Expr.add(new Expr.Load(ctxSlot, ValueType.FLOAT), val, ValueType.FLOAT) : val;
    }

    private static <S> ScoreSlot makeSlot(ScoreHolder holder, String obj, LiftCtx<S> ctx) {
        Map<String, ObjectiveKind> kinds = ctx.opts().objectiveKinds();
        ObjectiveKind k = kinds.get(obj);
        boolean isDummy = (k != null)
                ? (k == ObjectiveKind.DUMMY)
                : !kinds.containsKey(IrPack.AUTHORITATIVE_SNAPSHOT_KEY);
        return new ScoreSlot(holder, obj, isDummy);
    }

    private static boolean isComplexHolder(ScoreHolder h) {
        return h instanceof ScoreHolder.Selected
                || h instanceof ScoreHolder.MacroHolder
                || (h instanceof ScoreHolder.Named n && n.isWildcard());
    }

    private static boolean isComplexSlot(ScoreSlot s) {
        return s.hasDynamicObjective() || isComplexHolder(s.holder());
    }

    private static boolean isDirectScalarEntityField(EntityFieldId f) {
        return switch (f) {
            case POS_X, POS_Y, POS_Z,
                 ROT_YAW, ROT_PITCH,
                 MOTION_X, MOTION_Y, MOTION_Z,
                 HEALTH, ABSORPTION,
                 DISPLAY_INTERPOLATION, DISPLAY_START_INTERPOLATION, DISPLAY_VIEW_RANGE,
                 NO_GRAVITY, INVULNERABLE, SILENT, GLOWING, ON_FIRE, ON_GROUND,
                 AIR, FALL_DISTANCE, SELECTED_ITEM_SLOT, NO_AI, CUSTOM_NAME_VISIBLE -> true;
            default -> false;
        };
    }

    private static boolean isDirectListLengthEntityField(EntityFieldId f) {
        return switch (f) {
            case POS_XYZ, ROT_YP, MOTION_XYZ, TAGS, PASSENGERS -> true;
            default -> false;
        };
    }

    private static IrOp.Intrinsic complexScoreOp(ScoreSlot dst, ScoreArithKind kind, Expr rhsExpr, int line) {
        return new IrOp.Intrinsic(OpRegistry.SCORE_OP_COMPLEX,
                List.of(Expr.Const.ofObj(dst), Expr.Const.ofInt(kind.ordinal()), Expr.Const.ofObj(rhsExpr)),
                -1, line);
    }

    private static IrOp.Intrinsic storageOp(Object nsOrTpl, CompiledPath path, StorageOpKind kind,
                                            NbtValueExpr val, Expr scale, int line) {
        return new IrOp.Intrinsic(OpRegistry.STORAGE_ACCESS,
                List.of(Expr.Const.ofObj(nsOrTpl), Expr.Const.ofObj(path), Expr.Const.ofInt(kind.ordinal()),
                        Expr.Const.ofObj(val), scale),
                -1, line);
    }

    // ---- Phase 2 Domain 1 Value-Oriented Argument Lifters & Cross-Line Hole Canonicalization ----

    private static Map<String, String> buildCanonicalHoleAliases(List<SpineHoleSpec> globalHoles) {
        if (globalHoles == null || globalHoles.size() <= 1) {
            return Map.of();
        }
        Map<String, String> firstByKey = new LinkedHashMap<>();
        Map<String, String> aliases = new LinkedHashMap<>();
        for (SpineHoleSpec h : globalHoles) {
            if (!h.hasExactVarSlot() || h.staticPrefixChar() != '\0') {
                continue;
            }
            String ruleTag = canonicalRuleIdentity(h);
            if (ruleTag == null) {
                continue;
            }
            String key = h.exactVarName() + "|" + h.kind().name() + "|" + ruleTag
                    + "|" + h.minIntOrLong() + "|" + h.maxIntOrLong()
                    + "|" + Double.doubleToRawLongBits(h.minDouble())
                    + "|" + Double.doubleToRawLongBits(h.maxDouble());
            String canonical = firstByKey.putIfAbsent(key, h.syntheticParamName());
            if (canonical != null) {
                aliases.put(h.syntheticParamName(), canonical);
            }
        }
        return aliases.isEmpty() ? Map.of() : aliases;
    }

    private static String canonicalRuleIdentity(SpineHoleSpec h) {
        return switch (h.kind()) {
            case INT, LONG, DOUBLE, FLOAT, BOOL, SINGLE_WORD, QUOTABLE_STRING,
                 RESOURCE_NAMESPACE, RESOURCE_PATH, SCORE_HOLDER_TEXT, ENTITY_TARGET_TEXT,
                 NBT_PATH_KEY, SELECTOR_TAG -> h.kind().name();
            case PARSED_VALUE -> {
                var sn = h.sourceNode();
                if (sn instanceof com.mcfjit.frontend.packrat.jit.SpineIr.HoleLeaf hl) {
                    if (hl.rule().value() instanceof com.mcfjit.frontend.packrat.brigadier.OpaqueArgumentRule<?> oar) {
                        yield "opaque:" + oar.argumentType().getClass().getName();
                    }
                    yield "leaf:" + hl.rule().name().name();
                }
                if (sn instanceof com.mcfjit.frontend.packrat.jit.SpineIr.WrappedActionNode wa) {
                    yield "wa:" + wa.ruleName().name();
                }
                yield null;
            }
            default -> null;
        };
    }

    private static <S> String canonicalHoleName(String paramName, LiftCtx<S> ctx) {
        if (paramName == null || ctx == null || ctx.canonicalHoles() == null) {
            return paramName;
        }
        return ctx.canonicalHoles().getOrDefault(paramName, paramName);
    }

    private static <S> Expr canonicalizeExpr(Expr expr, LiftCtx<S> ctx) {
        if (expr instanceof Expr.MacroArg ma) {
            String canon = canonicalHoleName(ma.paramName(), ctx);
            return canon.equals(ma.paramName()) ? ma : new Expr.MacroArg(canon, ma.type());
        }
        return expr;
    }

    private static <S> boolean isSimpleNonForkingRunLeaf(List<StageView<S>> stages, int storeStageIdx) {
        if (storeStageIdx + 2 != stages.size() - 1) {
            return false;
        }
        List<ParsedCommandNode<S>> runNodes = stages.get(storeStageIdx + 1).nodes();
        if (runNodes.size() != 1 || !isLiteral(runNodes.get(0), "run")) {
            return false;
        }
        List<ParsedCommandNode<S>> leafNodes = stages.get(storeStageIdx + 2).nodes();
        if (leafNodes.isEmpty()) {
            return false;
        }
        String head = literalAt(leafNodes, 0);
        return head != null && !"execute".equals(head) && !"return".equals(head);
    }

    private <S> Expr liftObjectiveNameExpr(StageView<S> st, ParsedCommandNode<S> pn, LiftCtx<S> ctx) {
        String staticObj = unpackStaticString(st, pn);
        if (staticObj != null) {
            return Expr.Const.ofString(staticObj);
        }
        SpineHoleSpec hole = dynamicHoleOf(st, pn);
        if (hole == null) {
            return null;
        }
        if (hole.kind() == SpineHoleSpec.HoleKind.SINGLE_WORD
                || hole.kind() == SpineHoleSpec.HoleKind.QUOTABLE_STRING
                || hole.kind() == SpineHoleSpec.HoleKind.PARSED_VALUE) {
            String name = canonicalHoleName(hole.syntheticParamName(), ctx);
            recordParamType(ctx, hole.syntheticParamName(), hole.toMacroParamType());
            return new Expr.MacroArg(name, ValueType.STRING);
        }
        return null;
    }

    private <S> Expr liftObjectiveHandleArg(StageView<S> st, ParsedCommandNode<S> pn, LiftCtx<S> ctx) {
        Expr objName = liftObjectiveNameExpr(st, pn, ctx);
        if (objName == null) {
            return null;
        }
        return new Expr.Query(OpRegistry.SCORE_RESOLVE_OBJECTIVE, List.of(objName));
    }

    private <S> Expr liftScoreHolderRawArg(StageView<S> st, ParsedCommandNode<S> pn, LiftCtx<S> ctx) {
        ScoreHolder staticHolder = unpackStaticScoreHolder(st, pn, ctx);
        if (staticHolder != null) {
            return Expr.Const.ofObj(staticHolder);
        }
        SpineHoleSpec hole = dynamicHoleOf(st, pn);
        if (hole == null) {
            return null;
        }
        if (hole.kind() == SpineHoleSpec.HoleKind.SCORE_HOLDER_TEXT
                || hole.kind() == SpineHoleSpec.HoleKind.ENTITY_TARGET_TEXT
                || hole.kind() == SpineHoleSpec.HoleKind.SINGLE_WORD
                || hole.kind() == SpineHoleSpec.HoleKind.PARSED_VALUE) {
            String name = canonicalHoleName(hole.syntheticParamName(), ctx);
            recordParamType(ctx, hole.syntheticParamName(), hole.toMacroParamType());
            return new Expr.MacroArg(name, ValueType.OBJECT);
        }
        return null;
    }

    private <S> Expr liftScoreHolderHandleArg(StageView<S> st, ParsedCommandNode<S> pn, LiftCtx<S> ctx) {
        ScoreHolder staticHolder = unpackStaticScoreHolder(st, pn, ctx);
        if (staticHolder != null) {
            return Expr.Const.ofObj(staticHolder);
        }
        Expr rawHolder = liftScoreHolderRawArg(st, pn, ctx);
        if (rawHolder == null) {
            return null;
        }
        return new Expr.Query(OpRegistry.SCORE_RESOLVE_HOLDER, List.of(rawHolder));
    }

    private <S> Expr liftScoreRangeObjArg(StageView<S> st, ParsedCommandNode<S> pn, LiftCtx<S> ctx) {
        ScoreRange staticRange = unpackStaticIntRange(st, pn, ctx);
        if (staticRange != null) {
            return Expr.Const.ofObj(staticRange);
        }
        String argName = argNameOf(pn);
        if (argName != null) {
            SpineStageView.DynamicScoreRangeSlot slot = st.dynamicScoreRange(argName);
            if (slot != null) {
                Expr minExpr = slot.hasMin() ? canonicalizeExpr(slot.minExpr(), ctx) : Expr.ZERO_INT;
                Expr maxExpr = slot.hasMax() ? canonicalizeExpr(slot.maxExpr(), ctx) : Expr.ZERO_INT;
                return new Expr.Query(OpRegistry.RANGE_MAKE_INT,
                        List.of(minExpr, Expr.Const.ofBool(slot.hasMin()), maxExpr, Expr.Const.ofBool(slot.hasMax())));
            }
        }
        SpineHoleSpec hole = dynamicHoleOf(st, pn);
        if (hole != null && hole.kind() == SpineHoleSpec.HoleKind.PARSED_VALUE) {
            String name = canonicalHoleName(hole.syntheticParamName(), ctx);
            recordParamType(ctx, hole.syntheticParamName(), hole.toMacroParamType());
            return new Expr.MacroArg(name, ValueType.OBJECT);
        }
        return null;
    }

    private <S> Expr liftResourceIdObjArg(StageView<S> st, ParsedCommandNode<S> pn, boolean allowTag, LiftCtx<S> ctx) {
        if (allowTag) {
            McArgUnpacker.ResourceRef ref = unpackStaticResourceOrTag(st, pn, ctx);
            if (ref != null) {
                return Expr.Const.ofObj(ref.isTag() ? ("#" + ref.id()) : ref.id());
            }
        } else {
            ResourceId rid = unpackStaticResourceId(st, pn, ctx);
            if (rid != null) {
                return Expr.Const.ofObj(rid);
            }
        }
        String argName = argNameOf(pn);
        if (argName != null) {
            SpineStageView.DynamicResourceIdSlot slot = st.dynamicResourceId(argName);
            if (slot != null && (allowTag || !slot.isTag())) {
                Expr nsExpr = canonicalizeExpr(slot.nsExpr(), ctx);
                Expr pathExpr = canonicalizeExpr(slot.pathExpr(), ctx);
                return new Expr.Query(OpRegistry.ID_COMPOSE,
                        List.of(nsExpr, pathExpr, Expr.Const.ofBool(slot.isTag())));
            }
        }
        SpineHoleSpec hole = dynamicHoleOf(st, pn);
        if (hole != null && (hole.kind() == SpineHoleSpec.HoleKind.PARSED_VALUE
                || hole.kind() == SpineHoleSpec.HoleKind.SINGLE_WORD
                || hole.kind() == SpineHoleSpec.HoleKind.RESOURCE_PATH)) {
            String name = canonicalHoleName(hole.syntheticParamName(), ctx);
            recordParamType(ctx, hole.syntheticParamName(), hole.toMacroParamType());
            return new Expr.MacroArg(name, ValueType.OBJECT);
        }
        return null;
    }

    private <S> Expr liftStringArg(StageView<S> st, ParsedCommandNode<S> pn, LiftCtx<S> ctx) {
        String staticStr = unpackStaticString(st, pn);
        if (staticStr != null) {
            return Expr.Const.ofString(staticStr);
        }
        SpineHoleSpec hole = dynamicHoleOf(st, pn);
        if (hole == null) {
            return null;
        }
        if (hole.kind() == SpineHoleSpec.HoleKind.SINGLE_WORD
                || hole.kind() == SpineHoleSpec.HoleKind.QUOTABLE_STRING
                || hole.kind() == SpineHoleSpec.HoleKind.GREEDY_STRING
                || hole.kind() == SpineHoleSpec.HoleKind.PARSED_VALUE) {
            String name = canonicalHoleName(hole.syntheticParamName(), ctx);
            recordParamType(ctx, hole.syntheticParamName(), hole.toMacroParamType());
            return new Expr.MacroArg(name, ValueType.STRING);
        }
        return null;
    }

    private <S> Expr liftEntityTargetObjArg(StageView<S> st, ParsedCommandNode<S> pn, LiftCtx<S> ctx) {
        SelectorPlan sel = unpackStaticSelector(st, pn, ctx);
        if (sel != null) {
            return Expr.Const.ofObj(EntityRef.fromSelector(sel));
        }
        SpineStageView.DynamicSelectorSlot dynSlot = dynamicSelectorOf(st, pn);
        if (dynSlot != null) {
            return buildDynamicSelectorSpecExpr(dynSlot, ctx);
        }
        SpineHoleSpec hole = dynamicHoleOf(st, pn);
        if (hole != null && (hole.kind() == SpineHoleSpec.HoleKind.ENTITY_TARGET_TEXT
                || hole.kind() == SpineHoleSpec.HoleKind.PARSED_VALUE
                || hole.kind() == SpineHoleSpec.HoleKind.SINGLE_WORD)) {
            String name = canonicalHoleName(hole.syntheticParamName(), ctx);
            recordParamType(ctx, hole.syntheticParamName(), hole.toMacroParamType());
            return new Expr.MacroArg(name, ValueType.OBJECT);
        }
        return null;
    }

    // ---- Phase 4 Domain-3 Dynamic Entity Selector & Filter Pushdown Helpers ----

    private <S> SpineStageView.DynamicSelectorSlot dynamicSelectorOf(StageView<S> st, ParsedCommandNode<S> pn) {
        String argName = argNameOf(pn);
        return argName != null ? st.dynamicSelector(argName) : null;
    }

    private <S> Expr liftGuaranteedSingleDynamicEntityExpr(StageView<S> st, ParsedCommandNode<S> pn, LiftCtx<S> ctx) {
        SpineStageView.DynamicSelectorSlot dynSlot = dynamicSelectorOf(st, pn);
        if (dynSlot != null && dynSlot.hints().isGuaranteedSingle()) {
            Expr specExpr = buildDynamicSelectorSpecExpr(dynSlot, ctx);
            return specExpr != null ? new Expr.Query(OpRegistry.ENTITY_RESOLVE_DYN, List.of(specExpr)) : null;
        }
        if (pn.getNode() instanceof ArgumentCommandNode<S, ?> argNode
                && ctx.unpacker().isSingleEntityArgumentType(argNode.getType())) {
            Expr targetObj = liftEntityTargetObjArg(st, pn, ctx);
            return targetObj != null ? new Expr.Query(OpRegistry.ENTITY_RESOLVE_DYN, List.of(targetObj)) : null;
        }
        return null;
    }

    private <S> Expr buildDynamicSelectorSpecExpr(SpineStageView.DynamicSelectorSlot slot, LiftCtx<S> ctx) {
        Expr cur = Expr.Const.ofObj(slot.staticBasePlan());
        for (SpineStageView.DynamicSelectorSlot.DynamicClause dc : slot.dynamicClauses()) {
            switch (dc) {
                case SpineStageView.DynamicSelectorSlot.TagClause tc -> {
                    Expr tagE = canonicalizeAndRecordExpr(tc.tagExpr(), MacroParamSchema.MacroParamType.STRING, ctx);
                    cur = new Expr.Query(OpRegistry.SELECTOR_WITH_CLAUSE,
                            List.of(cur, Expr.Const.ofInt(DynamicSelectorSpec.CLAUSE_TAG), tagE, Expr.Const.ofBool(tc.negated())));
                }
                case SpineStageView.DynamicSelectorSlot.DistanceClause dist -> {
                    Expr lo = dist.hasMin()
                            ? canonicalizeAndRecordExpr(dist.minExpr(), MacroParamSchema.MacroParamType.DOUBLE, ctx)
                            : Expr.ZERO_DBL;
                    Expr hi = dist.hasMax()
                            ? canonicalizeAndRecordExpr(dist.maxExpr(), MacroParamSchema.MacroParamType.DOUBLE, ctx)
                            : Expr.ZERO_DBL;
                    Expr rng = new Expr.Query(OpRegistry.RANGE_MAKE_DOUBLE,
                            List.of(lo, Expr.Const.ofBool(dist.hasMin()), hi, Expr.Const.ofBool(dist.hasMax())));
                    cur = new Expr.Query(OpRegistry.SELECTOR_WITH_CLAUSE,
                            List.of(cur, Expr.Const.ofInt(DynamicSelectorSpec.CLAUSE_DISTANCE_RANGE), rng, Expr.FALSE));
                }
                case SpineStageView.DynamicSelectorSlot.TypeClause ty -> {
                    Expr ns = canonicalizeAndRecordExpr(ty.nsExpr(), MacroParamSchema.MacroParamType.STRING, ctx);
                    Expr path = canonicalizeAndRecordExpr(ty.pathExpr(), MacroParamSchema.MacroParamType.STRING, ctx);
                    Expr composed = new Expr.Query(OpRegistry.ID_COMPOSE,
                            List.of(ns, path, Expr.Const.ofBool(ty.isTag())));
                    cur = new Expr.Query(OpRegistry.SELECTOR_WITH_CLAUSE,
                            List.of(cur, Expr.Const.ofInt(DynamicSelectorSpec.CLAUSE_TYPE), composed, Expr.Const.ofBool(ty.negated())));
                }
                case SpineStageView.DynamicSelectorSlot.NameClause nc -> {
                    Expr nameE = canonicalizeAndRecordExpr(nc.nameExpr(), MacroParamSchema.MacroParamType.STRING, ctx);
                    cur = new Expr.Query(OpRegistry.SELECTOR_WITH_CLAUSE,
                            List.of(cur, Expr.Const.ofInt(DynamicSelectorSpec.CLAUSE_NAME), nameE, Expr.Const.ofBool(nc.negated())));
                }
                case SpineStageView.DynamicSelectorSlot.LimitClause lc -> {
                    Expr limE = canonicalizeAndRecordExpr(lc.limitExpr(), MacroParamSchema.MacroParamType.INT, ctx);
                    cur = new Expr.Query(OpRegistry.SELECTOR_WITH_CLAUSE,
                            List.of(cur, Expr.Const.ofInt(DynamicSelectorSpec.CLAUSE_LIMIT), limE, Expr.FALSE));
                }
                case SpineStageView.DynamicSelectorSlot.NbtClause nbt -> {
                    NbtValueExpr canonNbt = canonicalizeNbtExpr(nbt.nbtExpr(), ctx);
                    recordNbtExprParamTypes(canonNbt, ctx);
                    Expr valObj = nbtValueToSingleTagExpr(canonNbt, ctx);
                    if (valObj == null) return null;
                    cur = new Expr.Query(OpRegistry.SELECTOR_WITH_CLAUSE,
                            List.of(cur, Expr.Const.ofInt(DynamicSelectorSpec.CLAUSE_NBT), valObj, Expr.Const.ofBool(nbt.negated())));
                }
                case SpineStageView.DynamicSelectorSlot.ScoreClause sc -> {
                    Expr objE = canonicalizeAndRecordExpr(sc.objectiveExpr(), MacroParamSchema.MacroParamType.STRING, ctx);
                    Expr lo = sc.hasMin()
                            ? canonicalizeAndRecordExpr(sc.minExpr(), MacroParamSchema.MacroParamType.INT, ctx)
                            : Expr.ZERO_INT;
                    Expr hi = sc.hasMax()
                            ? canonicalizeAndRecordExpr(sc.maxExpr(), MacroParamSchema.MacroParamType.INT, ctx)
                            : Expr.ZERO_INT;
                    Expr rng = new Expr.Query(OpRegistry.RANGE_MAKE_INT,
                            List.of(lo, Expr.Const.ofBool(sc.hasMin()), hi, Expr.Const.ofBool(sc.hasMax())));
                    cur = new Expr.Query(OpRegistry.SELECTOR_WITH_CLAUSE,
                            List.of(cur, Expr.Const.ofInt(DynamicSelectorSpec.CLAUSE_SCORE_OBJ), objE, Expr.FALSE));
                    cur = new Expr.Query(OpRegistry.SELECTOR_WITH_CLAUSE,
                            List.of(cur, Expr.Const.ofInt(DynamicSelectorSpec.CLAUSE_SCORE_RANGE), rng, Expr.FALSE));
                }
                case SpineStageView.DynamicSelectorSlot.CoordClause ignored -> {
                    return null;
                }
                case SpineStageView.DynamicSelectorSlot.RawClause ignored -> {
                    return null;
                }
            }
        }
        return cur;
    }

    private <S> Expr buildPushedDownFilterExpr(
            SpineStageView.DynamicSelectorSlot slot,
            Expr elemExpr,
            LiftCtx<S> ctx
    ) {
        Expr combined = null;
        for (SpineStageView.DynamicSelectorSlot.DynamicClause dc : slot.dynamicClauses()) {
            Expr clauseCond = switch (dc) {
                case SpineStageView.DynamicSelectorSlot.TagClause tc -> {
                    Expr tagE = canonicalizeAndRecordExpr(tc.tagExpr(), MacroParamSchema.MacroParamType.STRING, ctx);
                    Expr hasTag = new Expr.Query(OpRegistry.ENTITY_HAS_TAG_LOCAL, List.of(elemExpr, tagE));
                    yield tc.negated() ? Expr.not(hasTag) : hasTag;
                }
                case SpineStageView.DynamicSelectorSlot.DistanceClause dist -> {
                    if (slot.hints().hasStaticOriginOverride()) yield null;
                    Expr lo = dist.hasMin()
                            ? canonicalizeAndRecordExpr(dist.minExpr(), MacroParamSchema.MacroParamType.DOUBLE, ctx)
                            : Expr.ZERO_DBL;
                    Expr hi = dist.hasMax()
                            ? canonicalizeAndRecordExpr(dist.maxExpr(), MacroParamSchema.MacroParamType.DOUBLE, ctx)
                            : Expr.ZERO_DBL;
                    yield new Expr.Query(OpRegistry.ENTITY_IN_DISTANCE_LOCAL,
                            List.of(elemExpr, lo, hi,
                                    Expr.Const.ofBool(dist.hasMin()), Expr.Const.ofBool(dist.hasMax())));
                }
                case SpineStageView.DynamicSelectorSlot.NameClause nc -> {
                    Expr nameE = canonicalizeAndRecordExpr(nc.nameExpr(), MacroParamSchema.MacroParamType.STRING, ctx);
                    yield new Expr.Query(OpRegistry.ENTITY_MATCHES_NAME_LOCAL,
                            List.of(elemExpr, nameE, Expr.Const.ofBool(nc.negated())));
                }
                case SpineStageView.DynamicSelectorSlot.ScoreClause sc -> {
                    Expr objE = canonicalizeAndRecordExpr(sc.objectiveExpr(), MacroParamSchema.MacroParamType.STRING, ctx);
                    Expr lo = sc.hasMin()
                            ? canonicalizeAndRecordExpr(sc.minExpr(), MacroParamSchema.MacroParamType.INT, ctx)
                            : Expr.ZERO_INT;
                    Expr hi = sc.hasMax()
                            ? canonicalizeAndRecordExpr(sc.maxExpr(), MacroParamSchema.MacroParamType.INT, ctx)
                            : Expr.ZERO_INT;
                    Expr objHandle = new Expr.Query(OpRegistry.SCORE_RESOLVE_OBJECTIVE, List.of(objE));
                    Expr rangeObj = new Expr.Query(OpRegistry.RANGE_MAKE_INT,
                            List.of(lo, Expr.Const.ofBool(sc.hasMin()), hi, Expr.Const.ofBool(sc.hasMax())));
                    Expr tri = new Expr.Query(OpRegistry.QUERY_SCORE_MATCHES_DYN,
                            List.of(elemExpr, objHandle, rangeObj));
                    yield Expr.eq(tri, Expr.Const.ofInt(1));
                }
                default -> null;
            };
            if (clauseCond == null) {
                return null;
            }
            combined = (combined == null) ? clauseCond : Expr.and(combined, clauseCond);
        }
        return combined;
    }

    private <S> Expr canonicalizeAndRecordExpr(
            Expr expr,
            MacroParamSchema.MacroParamType paramType,
            LiftCtx<S> ctx
    ) {
        if (expr instanceof Expr.MacroArg ma) {
            recordParamType(ctx, ma.paramName(), paramType);
            String canon = canonicalHoleName(ma.paramName(), ctx);
            return canon.equals(ma.paramName()) ? ma : new Expr.MacroArg(canon, ma.type());
        }
        return expr;
    }

    private <S> Expr nbtExprToCallArgExpr(NbtValueExpr expr, LiftCtx<S> ctx) {
        if (expr instanceof NbtValueExpr.Literal lit) {
            return literalNbtToArgExpr(lit.value());
        }
        if (expr instanceof NbtValueExpr.MacroParam mp) {
            return new Expr.MacroArg(canonicalHoleName(mp.paramName(), ctx), ValueType.OBJECT);
        }
        if (expr instanceof NbtValueExpr.MacroTemplateCompound
                || expr instanceof NbtValueExpr.MacroTemplateList
                || expr instanceof NbtValueExpr.MacroTemplateTypedArray) {
            return new Expr.NbtTemplate(expr);
        }
        return null;
    }

    // ---- Phase 3 Domain-2 Dynamic NBT Path Lifting Helpers ----

    private record LiftedNbtPath(
            CompiledPath staticPath,
            SpineStageView.DynamicNbtPathSlot dynamicSlot,
            Expr opaquePathExpr
    ) {
        boolean isSimpleKeyIndexChain() {
            if (staticPath != null) {
                if (staticPath.isEmpty()) return false;
                for (CompiledPath.PathSegment seg : staticPath.segments()) {
                    if (!(seg instanceof CompiledPath.PathSegment.FieldKey)
                            && !(seg instanceof CompiledPath.PathSegment.Index)) {
                        return false;
                    }
                }
                return true;
            }
            return dynamicSlot != null && dynamicSlot.isSimpleKeyOrIndexChain();
        }

        int segmentCount() {
            if (staticPath != null) return staticPath.segments().size();
            if (dynamicSlot != null) return dynamicSlot.segments().size();
            return 0;
        }
    }

    private <S> LiftedNbtPath liftDynamicNbtPath(StageView<S> st, ParsedCommandNode<S> pn, LiftCtx<S> ctx) {
        CompiledPath staticPath = unpackStaticNbtPath(st, pn, ctx);
        if (staticPath != null) {
            return new LiftedNbtPath(staticPath, null, null);
        }
        String argName = argNameOf(pn);
        if (argName != null) {
            SpineStageView.DynamicNbtPathSlot slot = st.dynamicNbtPath(argName);
            if (slot != null && !slot.segments().isEmpty()) {
                for (SpineStageView.DynamicNbtPathSlot.SegmentExpr seg : slot.segments()) {
                    if (seg instanceof SpineStageView.DynamicNbtPathSlot.DynamicFieldKeySeg fk
                            && fk.keyExpr() instanceof Expr.MacroArg ma) {
                        recordParamType(ctx, ma.paramName(), MacroParamSchema.MacroParamType.STRING);
                    } else if (seg instanceof SpineStageView.DynamicNbtPathSlot.DynamicIndexSeg idx
                            && idx.indexExpr() instanceof Expr.MacroArg ma) {
                        recordParamType(ctx, ma.paramName(), MacroParamSchema.MacroParamType.INT);
                    } else if (seg instanceof SpineStageView.DynamicNbtPathSlot.DynamicMatchObjectSeg mo) {
                        if (mo.keyExpr() instanceof Expr.MacroArg ma) {
                            recordParamType(ctx, ma.paramName(), MacroParamSchema.MacroParamType.STRING);
                        }
                        recordNbtExprParamTypes(canonicalizeNbtExpr(mo.filterExpr(), ctx), ctx);
                    } else if (seg instanceof SpineStageView.DynamicNbtPathSlot.DynamicMatchElementSeg me) {
                        recordNbtExprParamTypes(canonicalizeNbtExpr(me.filterExpr(), ctx), ctx);
                    } else if (seg instanceof SpineStageView.DynamicNbtPathSlot.DynamicRootFilterSeg rf) {
                        recordNbtExprParamTypes(canonicalizeNbtExpr(rf.filterExpr(), ctx), ctx);
                    }
                }
                return new LiftedNbtPath(null, slot, null);
            }
        }
        SpineHoleSpec hole = dynamicHoleOf(st, pn);
        if (hole != null && (hole.kind() == SpineHoleSpec.HoleKind.PARSED_VALUE
                || hole.kind() == SpineHoleSpec.HoleKind.NBT_PATH_KEY
                || hole.kind() == SpineHoleSpec.HoleKind.SINGLE_WORD)) {
            String name = canonicalHoleName(hole.syntheticParamName(), ctx);
            recordParamType(ctx, hole.syntheticParamName(), hole.toMacroParamType());
            return new LiftedNbtPath(null, null, new Expr.MacroArg(name, ValueType.OBJECT));
        }
        return null;
    }

    private <S> Expr buildSimpleNavExpr(Expr rootExpr, LiftedNbtPath path, LiftCtx<S> ctx) {
        return buildSimpleNavPrefixExpr(rootExpr, path, path.segmentCount(), ctx);
    }

    private <S> Expr buildSimpleNavPrefixExpr(Expr rootExpr, LiftedNbtPath path, int count, LiftCtx<S> ctx) {
        Expr cur = rootExpr;
        if (path.staticPath() != null) {
            List<CompiledPath.PathSegment> segs = path.staticPath().segments();
            for (int i = 0; i < count; i++) {
                CompiledPath.PathSegment seg = segs.get(i);
                if (seg instanceof CompiledPath.PathSegment.FieldKey fk) {
                    cur = new Expr.Query(OpRegistry.NBT_GET_KEY, List.of(cur, Expr.Const.ofString(fk.key())));
                } else if (seg instanceof CompiledPath.PathSegment.Index idx) {
                    cur = new Expr.Query(OpRegistry.NBT_GET_INDEX, List.of(cur, Expr.Const.ofInt(idx.index())));
                }
            }
            return cur;
        }
        List<SpineStageView.DynamicNbtPathSlot.SegmentExpr> segs = path.dynamicSlot().segments();
        for (int i = 0; i < count; i++) {
            SpineStageView.DynamicNbtPathSlot.SegmentExpr seg = segs.get(i);
            if (seg instanceof SpineStageView.DynamicNbtPathSlot.StaticSeg ss) {
                if (ss.segment() instanceof NbtPathPackratGrammar.PathSegment.FieldKey fk) {
                    cur = new Expr.Query(OpRegistry.NBT_GET_KEY, List.of(cur, Expr.Const.ofString(fk.key())));
                } else if (ss.segment() instanceof NbtPathPackratGrammar.PathSegment.IndexedElement ie) {
                    cur = new Expr.Query(OpRegistry.NBT_GET_INDEX, List.of(cur, Expr.Const.ofInt(ie.index())));
                }
            } else if (seg instanceof SpineStageView.DynamicNbtPathSlot.DynamicFieldKeySeg fk) {
                cur = new Expr.Query(OpRegistry.NBT_GET_KEY, List.of(cur, canonicalizeExpr(fk.keyExpr(), ctx)));
            } else if (seg instanceof SpineStageView.DynamicNbtPathSlot.DynamicIndexSeg idx) {
                cur = new Expr.Query(OpRegistry.NBT_GET_INDEX, List.of(cur, canonicalizeExpr(idx.indexExpr(), ctx)));
            }
        }
        return cur;
    }

    private <S> Expr extractFieldKeyAt(LiftedNbtPath path, int idx, LiftCtx<S> ctx) {
        if (idx < 0 || idx >= path.segmentCount()) return null;
        if (path.staticPath() != null) {
            return path.staticPath().segments().get(idx) instanceof CompiledPath.PathSegment.FieldKey fk
                    ? Expr.Const.ofString(fk.key()) : null;
        }
        if (path.dynamicSlot() != null) {
            var seg = path.dynamicSlot().segments().get(idx);
            if (seg instanceof SpineStageView.DynamicNbtPathSlot.StaticSeg ss
                    && ss.segment() instanceof NbtPathPackratGrammar.PathSegment.FieldKey fk) {
                return Expr.Const.ofString(fk.key());
            }
            if (seg instanceof SpineStageView.DynamicNbtPathSlot.DynamicFieldKeySeg fk) {
                return canonicalizeExpr(fk.keyExpr(), ctx);
            }
        }
        return null;
    }

    private <S> Expr buildDynamicPathObjExpr(LiftedNbtPath path, LiftCtx<S> ctx) {
        if (path.staticPath() != null) {
            return Expr.Const.ofObj(path.staticPath());
        }
        if (path.opaquePathExpr() != null) {
            return path.opaquePathExpr();
        }
        SpineStageView.DynamicNbtPathSlot slot = path.dynamicSlot();
        if (slot == null || slot.segments().isEmpty()) {
            return null;
        }
        Expr nullObj = new Expr.Const(null, ValueType.OBJECT);
        Expr chain = nullObj;
        for (SpineStageView.DynamicNbtPathSlot.SegmentExpr seg : slot.segments()) {
            if (seg instanceof SpineStageView.DynamicNbtPathSlot.StaticSeg ss) {
                NbtPathChain.StaticSegment staticSeg = toStaticChainSegment(ss.segment());
                chain = new Expr.Query(OpRegistry.NBT_PATH_PUSH,
                        List.of(chain, Expr.Const.ofInt(NbtPathChain.SEG_STATIC),
                                Expr.Const.ofObj(staticSeg), nullObj));
            } else if (seg instanceof SpineStageView.DynamicNbtPathSlot.DynamicFieldKeySeg fk) {
                chain = new Expr.Query(OpRegistry.NBT_PATH_PUSH,
                        List.of(chain, Expr.Const.ofInt(NbtPathChain.SEG_FIELD_KEY),
                                canonicalizeExpr(fk.keyExpr(), ctx), Expr.Const.ofBool(fk.quoted())));
            } else if (seg instanceof SpineStageView.DynamicNbtPathSlot.DynamicIndexSeg idx) {
                chain = new Expr.Query(OpRegistry.NBT_PATH_PUSH,
                        List.of(chain, Expr.Const.ofInt(NbtPathChain.SEG_INDEX),
                                canonicalizeExpr(idx.indexExpr(), ctx), nullObj));
            } else if (seg instanceof SpineStageView.DynamicNbtPathSlot.DynamicMatchObjectSeg mo) {
                Expr filterObj = nbtValueToSingleTagExpr(canonicalizeNbtExpr(mo.filterExpr(), ctx), ctx);
                if (filterObj == null) return null;
                chain = new Expr.Query(OpRegistry.NBT_PATH_PUSH,
                        List.of(chain, Expr.Const.ofInt(NbtPathChain.SEG_MATCH_OBJECT),
                                canonicalizeExpr(mo.keyExpr(), ctx), filterObj));
            } else if (seg instanceof SpineStageView.DynamicNbtPathSlot.DynamicMatchElementSeg me) {
                Expr filterObj = nbtValueToSingleTagExpr(canonicalizeNbtExpr(me.filterExpr(), ctx), ctx);
                if (filterObj == null) return null;
                chain = new Expr.Query(OpRegistry.NBT_PATH_PUSH,
                        List.of(chain, Expr.Const.ofInt(NbtPathChain.SEG_MATCH_ELEMENT),
                                filterObj, nullObj));
            } else if (seg instanceof SpineStageView.DynamicNbtPathSlot.DynamicRootFilterSeg rf) {
                Expr filterObj = nbtValueToSingleTagExpr(canonicalizeNbtExpr(rf.filterExpr(), ctx), ctx);
                if (filterObj == null) return null;
                chain = new Expr.Query(OpRegistry.NBT_PATH_PUSH,
                        List.of(chain, Expr.Const.ofInt(NbtPathChain.SEG_ROOT_FILTER),
                                filterObj, nullObj));
            } else {
                return null;
            }
        }
        return new Expr.Query(OpRegistry.NBT_BUILD_PATH_DYN, List.of(chain));
    }

    private static NbtPathChain.StaticSegment toStaticChainSegment(NbtPathPackratGrammar.PathSegment seg) {
        return switch (seg) {
            case NbtPathPackratGrammar.PathSegment.FieldKey fk -> NbtPathChain.StaticSegment.fieldKey(fk.key(), fk.quoted());
            case NbtPathPackratGrammar.PathSegment.IndexedElement ie -> NbtPathChain.StaticSegment.index(ie.index());
            case NbtPathPackratGrammar.PathSegment.AllElements ignored -> NbtPathChain.StaticSegment.allElements();
            case NbtPathPackratGrammar.PathSegment.RootFilter rf -> NbtPathChain.StaticSegment.rootFilter(rf.filter());
            case NbtPathPackratGrammar.PathSegment.MatchObject mo -> NbtPathChain.StaticSegment.matchObject(mo.key(), mo.quoted(), mo.filter());
            case NbtPathPackratGrammar.PathSegment.MatchElement me -> NbtPathChain.StaticSegment.matchElement(me.filter());
        };
    }

    private <S> Expr nbtValueToSingleTagExpr(NbtValueExpr expr, LiftCtx<S> ctx) {
        if (expr == null || expr instanceof NbtValueExpr.None) {
            return null;
        }
        if (expr instanceof NbtValueExpr.MacroParam mp && mp.numericHint() == null) {
            return new Expr.NbtTemplate(new NbtValueExpr.MacroParam(canonicalHoleName(mp.paramName(), ctx)));
        }
        return new Expr.NbtTemplate(canonicalizeNbtExpr(expr, ctx));
    }

    private static boolean mayProduceMultipleTags(NbtValueExpr expr) {
        CompiledPath p = switch (expr) {
            case NbtValueExpr.FromStorage fs -> fs.path();
            case NbtValueExpr.FromEntity fe -> fe.path();
            case NbtValueExpr.FromBlock fb -> fb.path();
            default -> null;
        };
        if (p == null || p.isEmpty()) return false;
        for (CompiledPath.PathSegment seg : p.segments()) {
            if (!(seg instanceof CompiledPath.PathSegment.FieldKey)
                    && !(seg instanceof CompiledPath.PathSegment.Index)) {
                return true;
            }
        }
        return false;
    }

    private <S> Expr nbtExprToCompoundArgExpr(NbtValueExpr expr, LiftCtx<S> ctx) {
        if (expr instanceof NbtValueExpr.Literal lit && lit.value() instanceof NbtValue.NbtCompound cmp) {
            return Expr.Const.ofNbt(cmp);
        }
        if (expr instanceof NbtValueExpr.MacroParam mp) {
            return new Expr.MacroArg(canonicalHoleName(mp.paramName(), ctx), ValueType.OBJECT);
        }
        if (expr instanceof NbtValueExpr.MacroTemplateCompound mtc) {
            return new Expr.NbtTemplate(mtc);
        }
        return null;
    }

    private static Expr literalNbtToArgExpr(NbtValue v) {
        if (v instanceof NbtValue.NbtInt i) return Expr.Const.ofInt(i.value());
        if (v instanceof NbtValue.NbtByte b) return Expr.Const.ofInt(b.value());
        if (v instanceof NbtValue.NbtShort s) return Expr.Const.ofInt(s.value());
        if (v instanceof NbtValue.NbtLong l) return Expr.Const.ofNbt(l);
        if (v instanceof NbtValue.NbtDouble d) return Expr.Const.ofDouble(d.value());
        if (v instanceof NbtValue.NbtFloat f) return Expr.Const.ofFloat(f.value());
        if (v instanceof NbtValue.NbtString s) return Expr.Const.ofString(s.value());
        return Expr.Const.ofNbt(v);
    }

    private static <S> String sliceStageRaw(StageView<S> st) {
        CommandContext<S> cc = st.plainContextOrNull();
        if (cc != null) {
            return sliceStageRange(cc.getInput(), cc.getRange());
        }
        List<ParsedCommandNode<S>> nodes = st.nodes();
        if (!nodes.isEmpty()) {
            StringRange r = new StringRange(nodes.get(0).getRange().getStart(),
                    nodes.get(nodes.size() - 1).getRange().getEnd());
            return sliceStageRange(st.rawInput(), r);
        }
        return st.rawInput() != null ? st.rawInput() : "";
    }

    private static NumericType parseNumericType(String raw) {
        try {
            return NumericType.parse(raw);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static boolean isSelectorGuaranteedNonPlayer(SelectorPlan sel) {
        if (sel == null) return false;
        if (sel.entityType() != null && !sel.entityType().contains("#")) {
            boolean isPlayerType = "minecraft:player".equals(sel.entityType());
            if (!sel.entityTypeNegated() && !isPlayerType) return true;
            if (sel.entityTypeNegated() && isPlayerType) return true;
        }
        return false;
    }

    private static String sliceStageRange(String input, StringRange range) {
        if (input == null) return "";
        if (range == null || range.getStart() < 0 || range.getEnd() > input.length() || range.getStart() > range.getEnd()) {
            return input;
        }
        return input.substring(range.getStart(), range.getEnd());
    }

    private static <S> Object safeGetPlainArg(CommandContext<S> ctx, String name) {
        try {
            return ctx.getArgument(name, Object.class);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }
}
