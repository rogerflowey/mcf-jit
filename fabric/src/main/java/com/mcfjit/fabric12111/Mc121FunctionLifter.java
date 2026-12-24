package com.mcfjit.fabric12111;

import com.google.gson.JsonElement;
import com.mcfjit.fabric12111.mixin.AccessorBuildContexts;
import com.mcfjit.fabric12111.mixin.AccessorMacroEntry;
import com.mcfjit.fabric12111.mixin.AccessorMacroFunction;
import com.mcfjit.fabric12111.mixin.AccessorMacroPlainTextEntry;
import com.mcfjit.frontend.lift.BrigadierToIrLifter;
import com.mcfjit.frontend.packrat.BrigadierIncrementalMacroEngine;
import com.mcfjit.jit.macro.IrPhase2Compiler;
import com.mcfjit.jit.macro.Tier4FusedMacroFunction;
import com.mcfjit.frontend.predicate.JsonPredicateLowerer;
import com.mcfjit.frontend.template.StringTemplateParser;
import com.mcfjit.ir.model.FunctionKind;
import com.mcfjit.ir.model.IrFunction;
import com.mcfjit.ir.model.MacroParamSchema;
import com.mcfjit.ir.model.ObjectiveKind;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.context.ContextChain;
import com.mojang.brigadier.context.ParsedCommandNode;
import com.mojang.brigadier.tree.LiteralCommandNode;
import com.mojang.serialization.DynamicOps;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.execution.UnboundEntryAction;
import net.minecraft.commands.execution.tasks.BuildContexts;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.commands.functions.MacroFunction;
import net.minecraft.commands.functions.PlainTextFunction;
import net.minecraft.commands.functions.StringTemplate;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Field;
import java.util.*;
import java.util.function.Function;

/**
 * Unified MC 1.21.1–1.21.11 Brigadier function lifter:
 * <ul>
 *   <li>{@link PlainTextFunction}: lifts directly from pre-parsed {@link PlainTextFunction#entries()}
 *       ({@link BuildContexts} &rarr; {@link ContextChain} + original {@link UnboundEntryAction})
 *       with ZERO re-parsing!</li>
 *   <li>{@link MacroFunction}: lifts {@code PlainTextEntry} directly from its pre-parsed
 *       {@link UnboundEntryAction}, emits {@code DynamicMacroLine} for {@code MacroEntry}s, and
 *       builds Wave R4 whole-function atomic {@link Tier4FusedMacroFunction}s.</li>
 *   <li>Custom third-party {@link CommandFunction} implementations fall back cleanly to
 *       {@link FunctionSourceCapture} + {@link McFunctionParser}.</li>
 * </ul>
 */
public final class Mc121FunctionLifter {

    // Reflection fallbacks ONLY for non-Mixin JUnit environments
    private static final Field F_BUILD_INPUT = findField(BuildContexts.class, "commandInput");
    private static final Field F_BUILD_COMMAND = findField(BuildContexts.class, "command");
    private static final Field F_MACRO_ENTRIES = findField(MacroFunction.class, "entries");
    private static final Field F_MACRO_PARAMS = findField(MacroFunction.class, "parameters");

    private Mc121FunctionLifter() {}

    /**
     * Lifts any Vanilla {@link PlainTextFunction} or {@link MacroFunction} directly from its
     * pre-parsed entries via {@link BrigadierToIrLifter}, falling back to {@code fallbackRawLines}
     * ONLY for non-standard/custom {@link CommandFunction} subclasses.
     */
    @Nullable
    public static IrFunction liftFunction(
            ResourceId fnId,
            @Nullable CommandFunction<CommandSourceStack> mcFn,
            @Nullable List<String> fallbackRawLines,
            @Nullable CommandDispatcher<CommandSourceStack> dispatcher,
            @Nullable CommandSourceStack compileSource,
            @Nullable DynamicOps<JsonElement> predicateJsonOps,
            Map<String, ObjectiveKind> objectiveKinds,
            @Nullable Function<ResourceId, JsonPredicateLowerer.ResolvedPredicate> predicateResolver
    ) {
        if (mcFn instanceof PlainTextFunction<CommandSourceStack> ptf) {
            return liftPlainTextFunction(fnId, ptf, predicateJsonOps, objectiveKinds, predicateResolver);
        }
        if (mcFn instanceof MacroFunction<CommandSourceStack> mf) {
            return liftMacroFunction(fnId, mf, dispatcher, compileSource, predicateJsonOps, objectiveKinds, predicateResolver);
        }
        if (fallbackRawLines != null) {
            String joined = String.join("\n", fallbackRawLines);
            Function<String, String> legacyPredResolver = predicateResolver == null ? null : idStr -> {
                try {
                    var rp = predicateResolver.apply(ResourceId.parse(idStr));
                    return (rp != null && rp.json() != null) ? rp.json().toString() : null;
                } catch (RuntimeException ex) {
                    return null;
                }
            };
            return new McFunctionParser().parseFunction(fnId, joined, objectiveKinds, null, legacyPredResolver);
        }
        return null;
    }

    /** Zero-reparse lift of a Vanilla {@link PlainTextFunction} directly from {@code entries()}. */
    public static IrFunction liftPlainTextFunction(
            ResourceId fnId,
            PlainTextFunction<CommandSourceStack> ptf,
            @Nullable DynamicOps<JsonElement> predicateJsonOps,
            Map<String, ObjectiveKind> objectiveKinds,
            @Nullable Function<ResourceId, JsonPredicateLowerer.ResolvedPredicate> predicateResolver
    ) {
        List<UnboundEntryAction<CommandSourceStack>> rawEntries = ptf.entries();
        List<BrigadierToIrLifter.FunctionEntry<CommandSourceStack>> entries = new ArrayList<>(rawEntries.size());
        IdentityHashMap<Object, String> slices = new IdentityHashMap<>(rawEntries.size() * 4);

        int lineNo = 1;
        for (UnboundEntryAction<CommandSourceStack> uea : rawEntries) {
            if (Thread.currentThread().isInterrupted()) return null;
            BuildContextsExtract extracted = extractBuildContexts(uea);
            if (extracted == null) {
                return null; // Custom/synthetic non-BuildContexts entry -> fail closed to Vanilla!
            }
            Mc121ArgUnpacker.indexPlainChainSlices(extracted.chain(), slices);
            entries.add(new BrigadierToIrLifter.FunctionEntry.PlainCommand<>(
                    extracted.chain(), uea, extracted.commandInput(), lineNo++));
        }

        Mc121ArgUnpacker unpacker = new Mc121ArgUnpacker(predicateJsonOps).withSliceIndex(slices);
        BrigadierToIrLifter.LiftOptions opts = new BrigadierToIrLifter.LiftOptions(
                objectiveKinds, predicateResolver, JsonPredicateLowerer.DEFAULT);
        return new BrigadierToIrLifter().liftFunction(fnId, entries, unpacker, opts);
    }

    /** Lifts a Vanilla {@link MacroFunction} using pre-parsed plain entries + Packrat Tier-4 macro slots. */
    @SuppressWarnings("unchecked")
    public static IrFunction liftMacroFunction(
            ResourceId fnId,
            MacroFunction<CommandSourceStack> mf,
            @Nullable CommandDispatcher<CommandSourceStack> dispatcher,
            @Nullable CommandSourceStack compileSource,
            @Nullable DynamicOps<JsonElement> predicateJsonOps,
            Map<String, ObjectiveKind> objectiveKinds,
            @Nullable Function<ResourceId, JsonPredicateLowerer.ResolvedPredicate> predicateResolver
    ) {
        List<?> rawEntries = getMacroEntries(mf);
        List<String> declaredParams = getMacroParameters(mf);
        if (rawEntries == null) {
            return null;
        }

        Mc121ArgUnpacker baseUnpacker = new Mc121ArgUnpacker(predicateJsonOps);
        IdentityHashMap<Object, String> slices = new IdentityHashMap<>(rawEntries.size() * 4);
        List<BrigadierToIrLifter.FunctionEntry<CommandSourceStack>> entries = new ArrayList<>(rawEntries.size());

        int lineNo = 1;
        for (Object rawEntry : rawEntries) {
            if (Thread.currentThread().isInterrupted()) return null;
            UnboundEntryAction<CommandSourceStack> plainAction = extractPlainTextEntryAction(rawEntry);
            if (plainAction != null) {
                BuildContextsExtract extracted = extractBuildContexts(plainAction);
                if (extracted == null) return null;
                Mc121ArgUnpacker.indexPlainChainSlices(extracted.chain(), slices);
                entries.add(new BrigadierToIrLifter.FunctionEntry.PlainCommand<>(
                        extracted.chain(), plainAction, extracted.commandInput(), lineNo++));
                continue;
            }

            MacroEntryExtract macroEntry = extractMacroEntry(rawEntry);
            if (macroEntry == null) {
                return null;
            }
            StringTemplate st = macroEntry.template();
            String rawTemplate = reconstructTemplateString(st);
            entries.add(new BrigadierToIrLifter.FunctionEntry.DynamicMacroLine<>(
                    rawTemplate, st.variables(), lineNo++));
        }

        Mc121ArgUnpacker unpacker = baseUnpacker.withSliceIndex(slices);
        BrigadierToIrLifter.LiftOptions opts = new BrigadierToIrLifter.LiftOptions(
                objectiveKinds, predicateResolver, JsonPredicateLowerer.DEFAULT);
        IrFunction lifted = new BrigadierToIrLifter().liftFunction(fnId, entries, unpacker, opts);

        // Preserve exact Vanilla MacroFunction declared parameter order & completeness
        // so missing required parameters are ALWAYS validated cleanly before entering compiled bytecode!
        if (declaredParams != null && !declaredParams.isEmpty()) {
            Map<String, MacroParamSchema.MacroParamType> inferred = new LinkedHashMap<>();
            for (MacroParamSchema ps : lifted.params()) {
                inferred.put(ps.name(), ps.type());
            }
            List<MacroParamSchema> aligned = new ArrayList<>(declaredParams.size());
            for (String pName : declaredParams) {
                aligned.add(new MacroParamSchema(pName,
                        inferred.getOrDefault(pName, MacroParamSchema.MacroParamType.ANY)));
            }
            for (MacroParamSchema extra : lifted.params()) {
                if (!declaredParams.contains(extra.name())) {
                    aligned.add(extra);
                }
            }
            if (!aligned.equals(lifted.params()) || lifted.kind() == FunctionKind.PLAIN) {
                FunctionKind kind = lifted.kind() == FunctionKind.PLAIN
                        ? FunctionKind.STRUCTURED_MACRO : lifted.kind();
                return new IrFunction(
                        lifted.id(), kind, aligned, lifted.body(), lifted.constPool(),
                        lifted.sourceFile(), lifted.rawTemplateLines());
            }
        }
        return lifted;
    }

    /**
     * Builds a Wave R4 whole-function atomic {@link Tier4FusedMacroFunction} from a live Vanilla
     * {@link MacroFunction}, preserving exact source order of static {@code PlainTextEntry}s and
     * dynamic {@code MacroEntry}s. Returns {@code null} if the function has no dynamic lines or
     * contains unrecognized custom entries.
     */
    @Nullable
    public static Tier4FusedMacroFunction<CommandSourceStack> buildTier4FusedMacroFunction(
            ResourceId fnId,
            MacroFunction<CommandSourceStack> mf,
            BrigadierIncrementalMacroEngine<CommandSourceStack> engine,
            BrigadierToIrLifter.LiftOptions liftOpts,
            IrPhase2Compiler phase2Compiler
    ) {
        return buildTier4FusedMacroFunction(fnId, mf, engine, liftOpts, phase2Compiler, null, null);
    }

    @Nullable
    public static Tier4FusedMacroFunction<CommandSourceStack> buildTier4FusedMacroFunction(
            ResourceId fnId,
            MacroFunction<CommandSourceStack> mf,
            BrigadierIncrementalMacroEngine<CommandSourceStack> engine,
            BrigadierToIrLifter.LiftOptions liftOpts,
            IrPhase2Compiler phase2Compiler,
            @Nullable java.util.concurrent.Executor asyncCompileExecutor,
            @Nullable java.util.function.BooleanSupplier generationValid
    ) {
        List<?> rawEntries = getMacroEntries(mf);
        List<String> declaredParams = getMacroParameters(mf);
        if (rawEntries == null || rawEntries.isEmpty() || declaredParams == null) {
            return null;
        }
        List<Tier4FusedMacroFunction.FunctionLine<CommandSourceStack>> fnLines = new ArrayList<>(rawEntries.size());
        int lineNo = 1;
        int dynamicCount = 0;
        for (Object rawEntry : rawEntries) {
            UnboundEntryAction<CommandSourceStack> plainAction = extractPlainTextEntryAction(rawEntry);
            if (plainAction != null) {
                BuildContextsExtract extracted = extractBuildContexts(plainAction);
                if (extracted == null) {
                    return null;
                }
                fnLines.add(new Tier4FusedMacroFunction.FunctionLine.PlainLine<>(
                        extracted.chain(), plainAction, extracted.commandInput(), lineNo++));
                continue;
            }
            MacroEntryExtract macroEntry = extractMacroEntry(rawEntry);
            if (macroEntry == null) {
                return null;
            }
            String rawTemplate = reconstructTemplateString(macroEntry.template());
            String normalized = normalizeTemplateLine(rawTemplate);
            if (normalized == null) {
                return null;
            }
            fnLines.add(new Tier4FusedMacroFunction.FunctionLine.DynamicLine<>(
                    StringTemplateParser.parse(normalized), normalized, lineNo++));
            dynamicCount++;
        }
        if (dynamicCount == 0) {
            return null;
        }
        return new Tier4FusedMacroFunction<>(
                fnId, engine, fnLines, declaredParams, liftOpts, phase2Compiler,
                asyncCompileExecutor, generationValid);
    }

    @Nullable
    private static String normalizeTemplateLine(@Nullable String rawTemplate) {
        if (rawTemplate == null || !rawTemplate.contains("$(")) {
            return null;
        }
        String s = rawTemplate.trim();
        if (s.startsWith("$")) {
            s = s.substring(1).trim();
        }
        if (s.startsWith("/")) {
            s = s.substring(1).trim();
        }
        return (s.isEmpty() || !s.contains("$(")) ? null : s;
    }

    /** Reconstructs the exact macro template text from a Vanilla {@link StringTemplate}. */
    static String reconstructTemplateString(StringTemplate template) {
        List<String> segs = template.segments();
        List<String> vars = template.variables();
        StringBuilder sb = new StringBuilder(64);
        for (int i = 0; i < vars.size(); i++) {
            sb.append(segs.get(i)).append("$(").append(vars.get(i)).append(')');
        }
        if (vars.size() < segs.size()) {
            sb.append(segs.get(vars.size()));
        }
        return sb.toString();
    }

    /** Penalty added to estimated op count when a function invokes sub-functions (triggering closure lifting). */
    static final int CLOSURE_CALL_COST_PENALTY = 256;

    /** Fast O(1) entry count estimate without parsing or lifting. */
    static int estimateEntryCount(@Nullable CommandFunction<CommandSourceStack> mcFn, @Nullable List<String> rawLines) {
        if (mcFn instanceof PlainTextFunction<CommandSourceStack> ptf) {
            return ptf.entries().size();
        }
        if (mcFn instanceof MacroFunction<CommandSourceStack> mf) {
            List<?> entries = getMacroEntries(mf);
            if (entries != null) return entries.size();
        }
        return rawLines != null ? rawLines.size() : -1;
    }

    /**
     * Estimates compilation cost including closure expansion: adds {@link #CLOSURE_CALL_COST_PENALTY}
     * whenever the function contains any sub-function call so root dispatchers (e.g. 5-line {@code #tick})
     * compile asynchronously off {@code Server thread} instead of stalling a tick on transitive closure lifting.
     */
    static int estimateClosureCompileCost(
            @Nullable CommandFunction<CommandSourceStack> mcFn,
            @Nullable List<String> rawLines
    ) {
        int entries = estimateEntryCount(mcFn, rawLines);
        if (entries <= 0) {
            return entries;
        }
        if (hasSubFunctionCall(mcFn, rawLines)) {
            return entries + CLOSURE_CALL_COST_PENALTY;
        }
        return entries;
    }

    static boolean hasSubFunctionCall(
            @Nullable CommandFunction<CommandSourceStack> mcFn,
            @Nullable List<String> rawLines
    ) {
        if (mcFn instanceof PlainTextFunction<CommandSourceStack> ptf) {
            List<UnboundEntryAction<CommandSourceStack>> list = ptf.entries();
            for (int i = 0, n = list.size(); i < n; i++) {
                BuildContextsExtract ex = extractBuildContexts(list.get(i));
                if (ex != null && chainCallsFunction(ex.chain())) {
                    return true;
                }
            }
            return false;
        }
        if (mcFn instanceof MacroFunction<CommandSourceStack> mf) {
            List<?> list = getMacroEntries(mf);
            if (list != null) {
                for (int i = 0, n = list.size(); i < n; i++) {
                    Object entry = list.get(i);
                    UnboundEntryAction<CommandSourceStack> plain = extractPlainTextEntryAction(entry);
                    if (plain != null) {
                        BuildContextsExtract ex = extractBuildContexts(plain);
                        if (ex != null && chainCallsFunction(ex.chain())) return true;
                    } else {
                        MacroEntryExtract me = extractMacroEntry(entry);
                        if (me != null && macroLineMayCallFunction(reconstructTemplateString(me.template()))) {
                            return true;
                        }
                    }
                }
                return false;
            }
        }
        if (rawLines != null) {
            for (int i = 0, n = rawLines.size(); i < n; i++) {
                if (macroLineMayCallFunction(rawLines.get(i))) return true;
            }
        }
        return false;
    }

    /**
     * Exact Brigadier {@link ContextChain} inspection: checks whether the chain's root command is
     * {@code function} or an {@code execute}/{@code return} chain containing {@code if/unless function}
     * or terminating in {@code function} (never fooled by {@code say a function b}).
     */
    static boolean chainCallsFunction(@Nullable ContextChain<CommandSourceStack> chain) {
        ContextChain<CommandSourceStack> cur = chain;
        boolean inExecute = false;
        while (cur != null) {
            List<ParsedCommandNode<CommandSourceStack>> nodes = cur.getTopContext().getNodes();
            if (!nodes.isEmpty() && nodes.get(0).getNode() instanceof LiteralCommandNode<?> head) {
                String lit = head.getLiteral();
                if ("function".equals(lit)) {
                    return true;
                }
                if ("execute".equals(lit)) {
                    inExecute = true;
                    if (executeStageHasIfFunction(nodes, 1)) return true;
                } else if (inExecute && executeStageHasIfFunction(nodes, 0)) {
                    return true;
                }
            }
            cur = cur.nextStage();
        }
        return false;
    }

    private static boolean executeStageHasIfFunction(List<ParsedCommandNode<CommandSourceStack>> nodes, int startIdx) {
        if (nodes.size() < startIdx + 2) return false;
        if (!(nodes.get(startIdx).getNode() instanceof LiteralCommandNode<?> kw)) return false;
        String k = kw.getLiteral();
        if (!"if".equals(k) && !"unless".equals(k)) return false;
        return nodes.get(startIdx + 1).getNode() instanceof LiteralCommandNode<?> target
                && "function".equals(target.getLiteral());
    }

    /**
     * Token-aware check for unparsed macro template lines and custom-function raw lines:
     * inspects only the command root (plus {@code run function} / {@code if|unless function} inside
     * {@code execute}/{@code return} chains, skipping quoted strings and balanced {@code {...}}/{@code [...]})
     * so chat/text commands such as {@code say a function b} never false-positive.
     */
    static boolean macroLineMayCallFunction(@Nullable String rawLine) {
        if (rawLine == null) return false;
        String s = rawLine.trim();
        if (s.isEmpty() || s.startsWith("#")) return false;
        if (s.startsWith("$")) s = s.substring(1).trim();
        if (s.startsWith("/")) s = s.substring(1).trim();
        if (s.isEmpty()) return false;

        int len = s.length();
        int tokEnd = scanTopLevelToken(s, 0);
        String head = s.substring(0, tokEnd);
        if ("function".equals(head) || head.contains("$(")) {
            return true;
        }
        if (!"execute".equals(head) && !"return".equals(head)) {
            return false;
        }

        int pos = tokEnd;
        String prev = head;
        while (pos < len) {
            while (pos < len && s.charAt(pos) <= ' ') pos++;
            if (pos >= len) break;
            int nextEnd = scanTopLevelToken(s, pos);
            String tok = s.substring(pos, nextEnd);
            if ("run".equals(prev)) {
                if ("function".equals(tok) || tok.contains("$(")) return true;
                if (!"execute".equals(tok) && !"return".equals(tok)) return false;
            } else if ("if".equals(prev) || "unless".equals(prev)) {
                if ("function".equals(tok) || tok.contains("$(")) return true;
            } else if ("execute".equals(prev) && tok.contains("$(")) {
                return true;
            }
            prev = tok;
            pos = nextEnd;
        }
        return false;
    }

    private static int scanTopLevelToken(String s, int start) {
        int len = s.length();
        int i = start;
        int braceDepth = 0;
        int bracketDepth = 0;
        boolean inQuote = false;
        char q = 0;
        while (i < len) {
            char c = s.charAt(i);
            if (inQuote) {
                if (c == '\\' && i + 1 < len) { i += 2; continue; }
                if (c == q) inQuote = false;
                i++;
                continue;
            }
            if (c <= ' ' && braceDepth == 0 && bracketDepth == 0) break;
            if (c == '"' || c == '\'') { inQuote = true; q = c; }
            else if (c == '{') braceDepth++;
            else if (c == '}' && braceDepth > 0) braceDepth--;
            else if (c == '[') bracketDepth++;
            else if (c == ']' && bracketDepth > 0) bracketDepth--;
            i++;
        }
        return i;
    }

    @SuppressWarnings("unchecked")
    @Nullable
    static List<String> getMacroParameters(MacroFunction<?> mf) {
        if (mf instanceof AccessorMacroFunction acc) {
            return acc.mcfjit$getParameters();
        }
        return (List<String>) readField(mf, F_MACRO_PARAMS);
    }

    @SuppressWarnings("unchecked")
    @Nullable
    static List<?> getMacroEntries(MacroFunction<?> mf) {
        if (mf instanceof AccessorMacroFunction acc) {
            return acc.mcfjit$getEntries();
        }
        return (List<?>) readField(mf, F_MACRO_ENTRIES);
    }

    private record BuildContextsExtract(String commandInput, ContextChain<CommandSourceStack> chain) {}

    @SuppressWarnings("unchecked")
    @Nullable
    private static BuildContextsExtract extractBuildContexts(UnboundEntryAction<CommandSourceStack> action) {
        if (action instanceof AccessorBuildContexts<?> acc) {
            String input = acc.mcfjit$getCommandInput();
            ContextChain<CommandSourceStack> chain = (ContextChain<CommandSourceStack>) acc.mcfjit$getCommand();
            if (input != null && chain != null) {
                return new BuildContextsExtract(input, chain);
            }
        }
        if (action instanceof BuildContexts<?> bc) {
            String input = (String) readField(bc, F_BUILD_INPUT);
            ContextChain<CommandSourceStack> chain = (ContextChain<CommandSourceStack>) readField(bc, F_BUILD_COMMAND);
            if (input != null && chain != null) {
                return new BuildContextsExtract(input, chain);
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    @Nullable
    private static UnboundEntryAction<CommandSourceStack> extractPlainTextEntryAction(Object rawEntry) {
        if (rawEntry instanceof AccessorMacroPlainTextEntry acc) {
            return (UnboundEntryAction<CommandSourceStack>) acc.mcfjit$getCompiledAction();
        }
        if (rawEntry != null && rawEntry.getClass().getName().endsWith("MacroFunction$PlainTextEntry")) {
            try {
                Field f = rawEntry.getClass().getDeclaredField("compiledAction");
                f.setAccessible(true);
                return (UnboundEntryAction<CommandSourceStack>) f.get(rawEntry);
            } catch (ReflectiveOperationException ignored) {
            }
        }
        return null;
    }

    private record MacroEntryExtract(StringTemplate template, @Nullable CommandSourceStack compilationContext) {}

    @Nullable
    private static MacroEntryExtract extractMacroEntry(Object rawEntry) {
        if (rawEntry instanceof AccessorMacroEntry acc) {
            StringTemplate st = acc.mcfjit$getTemplate();
            //? if >=1.20.5 {
            Object ctx = acc.mcfjit$getCompilationContext();
            //? } else {
            //Object ctx = null;
            //? }
            if (st != null) {
                return new MacroEntryExtract(st, ctx instanceof CommandSourceStack css ? css : null);
            }
        }
        if (rawEntry != null && rawEntry.getClass().getName().endsWith("MacroFunction$MacroEntry")) {
            try {
                Field fTpl = rawEntry.getClass().getDeclaredField("template");
                fTpl.setAccessible(true);
                StringTemplate st = (StringTemplate) fTpl.get(rawEntry);
                Object ctx = null;
                //? if >=1.20.5 {
                Field fCtx = rawEntry.getClass().getDeclaredField("compilationContext");
                fCtx.setAccessible(true);
                ctx = fCtx.get(rawEntry);
                //? }
                if (st != null) {
                    return new MacroEntryExtract(st, ctx instanceof CommandSourceStack css ? css : null);
                }
            } catch (ReflectiveOperationException ignored) {
            }
        }
        return null;
    }

    @Nullable
    private static Field findField(Class<?> cls, String name) {
        try {
            Field f = cls.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }

    @Nullable
    private static Object readField(Object obj, @Nullable Field f) {
        if (obj == null || f == null) return null;
        try {
            return f.get(obj);
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }
}
