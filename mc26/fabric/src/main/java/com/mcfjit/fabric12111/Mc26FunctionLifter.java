package com.mcfjit.fabric12111;

import com.mcfjit.fabric12111.mixin.AccessorBuildContexts;
//? if >=26.4 {
import com.mcfjit.fabric12111.mixin.AccessorCommandBox;
import net.minecraft.commands.CommandBox;
import net.minecraft.commands.ParseContext;
//? }
import com.mcfjit.fabric12111.mixin.AccessorMacroFunction;
import com.mcfjit.frontend.lift.BrigadierToIrLifter;
import com.mcfjit.frontend.predicate.JsonPredicateLowerer;
import com.mcfjit.frontend.template.PolymorphicMacroCache;
import com.mcfjit.frontend.template.TemplateCommandParser;
import com.mcfjit.frontend.template.TemplateContextChain;
import com.mcfjit.ir.model.FunctionKind;
import com.mcfjit.ir.model.IrFunction;
import com.mcfjit.ir.model.MacroParamSchema;
import com.mcfjit.ir.model.ObjectiveKind;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.context.ContextChain;
import com.mojang.brigadier.context.ParsedArgument;
import com.mojang.brigadier.context.ParsedCommandNode;
import com.mojang.brigadier.context.StringRange;
import com.mojang.brigadier.tree.ArgumentCommandNode;
import com.mojang.brigadier.tree.LiteralCommandNode;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.ScoreHolderArgument;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.commands.execution.UnboundEntryAction;
import net.minecraft.commands.execution.tasks.BuildContexts;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.commands.functions.MacroFunction;
import net.minecraft.commands.functions.PlainTextFunction;
import net.minecraft.commands.functions.StringTemplate;
import net.minecraft.server.MinecraftServer;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.function.Function;

/**
 * Unified MC 26.x Brigadier function lifter consuming Vanilla's already-parsed
 * {@link PlainTextFunction#entries()} and {@link MacroFunction} entries via
 * {@link BrigadierToIrLifter}, {@link TemplateCommandParser}, and {@link PolymorphicMacroCache}
 * (ADR-1 &amp; ADR-8).
 * <p>
 * Falls back to {@link FunctionSourceCapture} + {@link McFunctionParser} ONLY when a custom
 * non-Vanilla {@link CommandFunction} implementation is encountered.
 */
public final class Mc26FunctionLifter {

    private static final TemplateCommandParser TEMPLATE_PARSER = new TemplateCommandParser();

    private Mc26FunctionLifter() {}

    /**
     * Lifts a live Vanilla {@link CommandFunction} into an Orthogonal IR v2 {@link IrFunction}
     * with ZERO re-parsing for {@link PlainTextFunction}s and Brigadier graph lifting for
     * {@link MacroFunction}s.
     */
    @Nullable
    public static IrFunction liftCommandFunction(
            ResourceId fnId,
            @Nullable CommandFunction<CommandSourceStack> mcFn,
            @Nullable List<String> capturedFallbackLines,
            @Nullable MinecraftServer server,
            Mc26ArgUnpacker unpacker,
            Map<String, ObjectiveKind> objKinds,
            @Nullable Function<ResourceId, JsonPredicateLowerer.ResolvedPredicate> predicateResolver,
            @Nullable BiConsumer<String, PolymorphicMacroCache<?>> polyMacroRegistrar
    ) {
        BrigadierToIrLifter.LiftOptions opts = new BrigadierToIrLifter.LiftOptions(
                objKinds, predicateResolver, JsonPredicateLowerer.DEFAULT);

        if (mcFn instanceof PlainTextFunction<CommandSourceStack> ptf) {
            return liftPlainTextFunction(fnId, ptf, unpacker, opts);
        }
        if (mcFn instanceof MacroFunction<CommandSourceStack> mf) {
            return liftMacroFunction(fnId, mf, server, unpacker, opts, polyMacroRegistrar);
        }
        // Safe fallback for custom/non-Vanilla CommandFunction implementations (or headless tests)
        if (capturedFallbackLines != null) {
            String joined = String.join("\n", capturedFallbackLines);
            Function<String, String> legacyPredResolver = predicateResolver == null ? null : idStr -> {
                try {
                    JsonPredicateLowerer.ResolvedPredicate rp = predicateResolver.apply(ResourceId.parse(idStr));
                    return (rp != null && rp.json() != null) ? rp.json().toString() : null;
                } catch (RuntimeException ex) {
                    return null;
                }
            };
            return new McFunctionParser().parseFunction(fnId, joined, objKinds, null, legacyPredResolver);
        }
        return null;
    }

    /**
     * Lifts a Vanilla {@link PlainTextFunction} directly from its pre-parsed
     * {@code PlainTextFunction.entries()} ({@link BuildContexts.Unbound}) — ZERO re-parsing!
     */
    public static IrFunction liftPlainTextFunction(
            ResourceId fnId,
            PlainTextFunction<CommandSourceStack> ptf,
            Mc26ArgUnpacker unpacker,
            BrigadierToIrLifter.LiftOptions opts
    ) {
        List<UnboundEntryAction<CommandSourceStack>> rawEntries = ptf.entries();
        if (rawEntries == null) {
            return null;
        }
        List<BrigadierToIrLifter.FunctionEntry<CommandSourceStack>> entries = new ArrayList<>(rawEntries.size());
        IdentityHashMap<EntitySelector, String> capturedSelectors = null;
        int line = 1;
        for (UnboundEntryAction<CommandSourceStack> action : rawEntries) {
            if (Thread.currentThread().isInterrupted()) return null;
            ContextChain<CommandSourceStack> chain = extractContextChain(action);
            if (chain == null) {
                // Fail closed: custom/non-BuildContexts UnboundEntryAction must NEVER be dropped!
                return null;
            }
            capturedSelectors = captureSelectorsFromChain(chain, capturedSelectors);
            String rawInput = extractCommandInput(action);
            if (rawInput == null && chain.getTopContext() != null) {
                rawInput = chain.getTopContext().getInput();
            }
            if (rawInput == null) {
                return null;
            }
            entries.add(new BrigadierToIrLifter.FunctionEntry.PlainCommand<>(chain, action, rawInput, line));
            line++;
        }
        if (capturedSelectors != null) {
            Mc26ArgUnpacker.beginSelectorCaptureScope(capturedSelectors);
        }
        try {
            return new BrigadierToIrLifter().liftFunction(fnId, entries, unpacker, opts);
        } finally {
            if (capturedSelectors != null) {
                Mc26ArgUnpacker.endSelectorCaptureScope();
            }
        }
    }

    private static IdentityHashMap<EntitySelector, String> captureSelectorsFromChain(
            ContextChain<?> chain,
            @Nullable IdentityHashMap<EntitySelector, String> out
    ) {
        for (ContextChain<?> cur = chain; cur != null; cur = cur.nextStage()) {
            CommandContext<?> ctx = cur.getTopContext();
            if (ctx == null) continue;
            String input = ctx.getInput();
            if (input == null) continue;
            for (ParsedCommandNode<?> pn : ctx.getNodes()) {
                if (!(pn.getNode() instanceof ArgumentCommandNode<?, ?> an)) continue;
                Object val;
                try {
                    val = ctx.getArgument(an.getName(), Object.class);
                } catch (IllegalArgumentException ignored) {
                    continue;
                }
                EntitySelector es = null;
                if (val instanceof EntitySelector direct) {
                    es = direct;
                } else if (val instanceof ScoreHolderArgument.SelectorResult sr) {
                    es = Mc26ArgUnpacker.extractSelectorFromScoreHolderResult(sr);
                }
                if (es == null) continue;
                String slice = pn.getRange().get(input);
                if (slice == null || slice.isEmpty()) continue;
                if (out == null) out = new IdentityHashMap<>();
                out.put(es, slice);
            }
        }
        return out;
    }

    private static IdentityHashMap<EntitySelector, String> captureSelectorsFromTemplateChain(
            TemplateContextChain<?> chain,
            @Nullable IdentityHashMap<EntitySelector, String> out
    ) {
        String raw = chain.rawTemplate();
        if (raw == null) return out;
        for (TemplateContextChain.TemplateStage<?> mod : chain.modifierStages()) {
            out = captureSelectorsFromTemplateStage(mod, raw, out);
        }
        return captureSelectorsFromTemplateStage(chain.executableStage(), raw, out);
    }

    private static IdentityHashMap<EntitySelector, String> captureSelectorsFromTemplateStage(
            TemplateContextChain.TemplateStage<?> stage,
            String raw,
            @Nullable IdentityHashMap<EntitySelector, String> out
    ) {
        for (ParsedCommandNode<?> pn : stage.nodes()) {
            if (!(pn.getNode() instanceof ArgumentCommandNode<?, ?> an)) continue;
            ParsedArgument<?, ?> pa = stage.staticArg(an.getName());
            if (pa == null) continue;
            Object val = pa.getResult();
            EntitySelector es = null;
            if (val instanceof EntitySelector direct) {
                es = direct;
            } else if (val instanceof ScoreHolderArgument.SelectorResult sr) {
                es = Mc26ArgUnpacker.extractSelectorFromScoreHolderResult(sr);
            }
            if (es == null) continue;
            StringRange range = pn.getRange();
            if (range == null || range.getStart() < 0 || range.getEnd() > raw.length() || range.getStart() > range.getEnd()) {
                continue;
            }
            String slice = range.get(raw);
            if (slice == null || slice.isEmpty()) continue;
            if (out == null) out = new IdentityHashMap<>();
            out.put(es, slice);
        }
        return out;
    }

    /**
     * Lifts a Vanilla {@link MacroFunction} via its {@code PlainTextEntry}s (pre-parsed
     * {@link ContextChain}s) and {@code MacroEntry}s ({@link TemplateCommandParser} +
     * {@link PolymorphicMacroCache} for structural macros, falling back cleanly to
     * {@link BrigadierToIrLifter.FunctionEntry.DynamicMacroLine} when ambiguous/unrecognized).
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static IrFunction liftMacroFunction(
            ResourceId fnId,
            MacroFunction<CommandSourceStack> mf,
            @Nullable MinecraftServer server,
            Mc26ArgUnpacker unpacker,
            BrigadierToIrLifter.LiftOptions opts,
            @Nullable BiConsumer<String, PolymorphicMacroCache<?>> polyMacroRegistrar
    ) {
        List<?> rawEntries = extractMacroEntries(mf);
        List<String> declaredParams = ServerJitManager.getMacroParameters(mf);
        if (rawEntries == null) {
            return null;
        }
        CommandDispatcher<?> dispatcher = extractLiveDispatcher(server);
        Object compileSource = createCompileSource(server);

        List<BrigadierToIrLifter.FunctionEntry<Object>> entries = new ArrayList<>(rawEntries.size());
        IdentityHashMap<EntitySelector, String> capturedSelectors = null;
        int line = 1;
        for (Object rawEntry : rawEntries) {
            if (Thread.currentThread().isInterrupted()) return null;
            UnboundEntryAction<?> plainAction = extractPlainEntryAction(rawEntry);
            if (plainAction != null) {
                ContextChain<Object> chain = (ContextChain<Object>) (ContextChain<?>) extractContextChain(plainAction);
                if (chain == null) {
                    // Fail closed: custom/non-BuildContexts UnboundEntryAction must NEVER be dropped!
                    return null;
                }
                capturedSelectors = captureSelectorsFromChain(chain, capturedSelectors);
                String rawInput = extractCommandInput(plainAction);
                if (rawInput == null && chain.getTopContext() != null) {
                    rawInput = chain.getTopContext().getInput();
                }
                if (rawInput == null) {
                    return null;
                }
                entries.add(new BrigadierToIrLifter.FunctionEntry.PlainCommand<>(chain, plainAction, rawInput, line));
                line++;
                continue;
            }
            StringTemplate st = extractMacroEntryTemplate(rawEntry);
            if (st == null) {
                // Fail closed: unrecognized/mod-supplied MacroFunction.Entry must NEVER be dropped!
                return null;
            }
            String rawTemplate = reconstructRawTemplate(st);
            //? if <26.4 {
            //Object entryCtx = extractMacroEntryCompilationContext(rawEntry);
            //Object effectiveCompileSource = entryCtx != null ? entryCtx : compileSource;
            //? } else {
            Object effectiveCompileSource = compileSource;
            //? }
            Optional<TemplateContextChain<Object>> parsed = Optional.empty();
            if (dispatcher != null) {
                parsed = ((TemplateCommandParser) TEMPLATE_PARSER).parse(
                        (CommandDispatcher<Object>) dispatcher, rawTemplate, effectiveCompileSource, unpacker);
            }
            if (parsed.isPresent()) {
                TemplateContextChain<Object> tc = parsed.get();
                capturedSelectors = captureSelectorsFromTemplateChain(tc, capturedSelectors);
                entries.add(new BrigadierToIrLifter.FunctionEntry.TemplateCommand<>(tc, rawTemplate, line));
            } else {
                // Structural / keyword macro: register bounded PolymorphicMacroCache if structural var exists
                if (dispatcher != null && polyMacroRegistrar != null) {
                    Optional<PolymorphicMacroCache<Object>> poly = PolymorphicMacroCache.createAuto(
                            (CommandDispatcher<Object>) dispatcher, rawTemplate, effectiveCompileSource, unpacker);
                    poly.ifPresent(cache -> polyMacroRegistrar.accept(rawTemplate, cache));
                }
                entries.add(new BrigadierToIrLifter.FunctionEntry.DynamicMacroLine<>(rawTemplate, st.variables(), line));
            }
            line++;
        }
        IrFunction lifted;
        if (capturedSelectors != null) {
            Mc26ArgUnpacker.beginSelectorCaptureScope(capturedSelectors);
        }
        try {
            lifted = new BrigadierToIrLifter().liftFunction(fnId, entries, unpacker, opts);
        } finally {
            if (capturedSelectors != null) {
                Mc26ArgUnpacker.endSelectorCaptureScope();
            }
        }

        // Preserve exact Vanilla MacroFunction declared parameter order & completeness
        // so missing required parameters are ALWAYS validated cleanly before entering compiled bytecode!
        if (lifted != null && declaredParams != null && !declaredParams.isEmpty()) {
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
     * Reconstructs the exact macro template text (without leading {@code $}) from Vanilla's
     * {@link StringTemplate#segments()} and {@link StringTemplate#variables()}.
     */
    public static String reconstructRawTemplate(StringTemplate st) {
        List<String> segs = st.segments();
        List<String> vars = st.variables();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < vars.size(); i++) {
            sb.append(segs.get(i));
            sb.append("$(").append(vars.get(i)).append(')');
        }
        if (segs.size() > vars.size()) {
            sb.append(segs.get(vars.size()));
        }
        String raw = sb.toString().trim();
        return raw.startsWith("/") ? raw.substring(1).trim() : raw;
    }

    /**
     * Extracts the live read-only Brigadier {@link CommandDispatcher} from {@code server}.
     * On MC 26.4+, reads {@code ParseBox}'s {@code CommandBox.dispatcher}; on MC 26.1.2/26.3,
     * reads {@code Commands.getDispatcher()}.
     */
    @Nullable
    public static CommandDispatcher<?> extractLiveDispatcher(@Nullable MinecraftServer server) {
        if (server == null || server.getCommands() == null) return null;
        //? if >=26.4 {
        var parseBox = server.getCommands().parseBox();
        if (parseBox == null) return null;
        if (parseBox instanceof AccessorCommandBox acc) {
            return acc.mcfjit$getDispatcher();
        }
        try {
            if (COMMAND_BOX_DISPATCHER_FIELD != null) {
                return (CommandDispatcher<?>) COMMAND_BOX_DISPATCHER_FIELD.get(parseBox);
            }
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError vme) throw vme;
        }
        return null;
        //? } else {
        //return server.getCommands().getDispatcher();
        //? }
    }

    @Nullable
    public static Object createCompileSource(@Nullable MinecraftServer server) {
        if (server == null) return null;
        try {
            CommandSourceStack sender = CommandDispatchRuntimeOps.createFunctionCompileSource(server);
            if (sender == null) return null;
            //? if >=26.4 {
            ServerJitManager mgr = ServerJitManager.getIfPresent(server);
            return mgr != null ? mgr.cachedParseContext(sender) : ParseContext.of(sender);
            //? } else {
            //return sender;
            //? }
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError vme) throw vme;
            return null;
        }
    }

    /** Penalty added to estimated op count when a function invokes sub-functions (triggering closure lifting). */
    static final int CLOSURE_CALL_COST_PENALTY = 256;

    /** Estimates entry/line count without parsing for {@code LazyFunctionProvider.estimateOpCount}. */
    public static int estimateEntryCount(@Nullable CommandFunction<?> fn, @Nullable List<String> fallbackLines) {
        if (fn instanceof PlainTextFunction<?> ptf) {
            return ptf.entries().size();
        }
        if (fn instanceof MacroFunction<?> mf) {
            List<?> entries = extractMacroEntries(mf);
            if (entries != null) return entries.size();
        }
        return fallbackLines != null ? fallbackLines.size() : -1;
    }

    /**
     * Estimates compilation cost including closure expansion so root functions invoking sub-functions
     * compile asynchronously off {@code Server thread}.
     */
    public static int estimateClosureCompileCost(@Nullable CommandFunction<?> fn, @Nullable List<String> fallbackLines) {
        int entries = estimateEntryCount(fn, fallbackLines);
        if (entries <= 0) {
            return entries;
        }
        if (hasSubFunctionCall(fn, fallbackLines)) {
            return entries + CLOSURE_CALL_COST_PENALTY;
        }
        return entries;
    }

    static boolean hasSubFunctionCall(@Nullable CommandFunction<?> fn, @Nullable List<String> fallbackLines) {
        if (fn instanceof PlainTextFunction<?> ptf) {
            List<?> list = ptf.entries();
            if (list == null) return false;
            for (int i = 0; i < list.size(); i++) {
                Object entry = list.get(i);
                ContextChain<?> chain = extractContextChain(entry);
                if (chain != null) {
                    if (chainCallsFunction(chain)) return true;
                } else if (macroLineMayCallFunction(extractCommandInput(entry))) {
                    return true;
                }
            }
            return false;
        }
        if (fn instanceof MacroFunction<?> mf) {
            List<?> list = extractMacroEntries(mf);
            if (list != null) {
                for (int i = 0; i < list.size(); i++) {
                    Object entry = list.get(i);
                    UnboundEntryAction<?> plain = extractPlainEntryAction(entry);
                    if (plain != null) {
                        ContextChain<?> chain = extractContextChain(plain);
                        if (chain != null) {
                            if (chainCallsFunction(chain)) return true;
                        } else if (macroLineMayCallFunction(extractCommandInput(plain))) {
                            return true;
                        }
                    } else {
                        StringTemplate st = extractMacroEntryTemplate(entry);
                        if (st != null && macroLineMayCallFunction(reconstructRawTemplate(st))) {
                            return true;
                        }
                    }
                }
                return false;
            }
        }
        if (fallbackLines != null) {
            for (int i = 0; i < fallbackLines.size(); i++) {
                if (macroLineMayCallFunction(fallbackLines.get(i))) return true;
            }
        }
        return false;
    }

    /**
     * Inspects a pre-parsed Brigadier {@link ContextChain} directly via its parsed command nodes:
     * returns {@code true} iff the chain invokes {@code function}, an {@code execute}/{@code return}
     * chain terminating in {@code function}, or {@code execute if|unless function}.
     */
    static boolean chainCallsFunction(@Nullable ContextChain<?> chain) {
        ContextChain<?> cur = chain;
        boolean inExecute = false;
        while (cur != null) {
            CommandContext<?> ctx = cur.getTopContext();
            List<? extends ParsedCommandNode<?>> nodes = ctx != null ? ctx.getNodes() : List.of();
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

    private static boolean executeStageHasIfFunction(List<? extends ParsedCommandNode<?>> nodes, int startIdx) {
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

    // ---- BuildContexts & MacroFunction Entry Extractors (Mixin + Headless Test Fallback) ----

    @SuppressWarnings("unchecked")
    @Nullable
    static <S> ContextChain<S> extractContextChain(Object unboundAction) {
        if (unboundAction instanceof AccessorBuildContexts acc) {
            return (ContextChain<S>) acc.mcfjit$getCommand();
        }
        if (unboundAction instanceof BuildContexts<?> bc && BUILD_CONTEXTS_COMMAND_FIELD != null) {
            try {
                return (ContextChain<S>) BUILD_CONTEXTS_COMMAND_FIELD.get(bc);
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError vme) throw vme;
            }
        }
        return null;
    }

    @Nullable
    static String extractCommandInput(Object unboundAction) {
        if (unboundAction instanceof AccessorBuildContexts acc) {
            return acc.mcfjit$getCommandInput();
        }
        if (unboundAction instanceof BuildContexts<?> bc && BUILD_CONTEXTS_INPUT_FIELD != null) {
            try {
                return (String) BUILD_CONTEXTS_INPUT_FIELD.get(bc);
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError vme) throw vme;
            }
        }
        return null;
    }

    @Nullable
    static List<?> extractMacroEntries(MacroFunction<?> mf) {
        if (mf instanceof AccessorMacroFunction acc) {
            return acc.mcfjit$getEntries();
        }
        if (MACRO_ENTRIES_FIELD != null) {
            try {
                return (List<?>) MACRO_ENTRIES_FIELD.get(mf);
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError vme) throw vme;
            }
        }
        return null;
    }

    @Nullable
    private static UnboundEntryAction<?> extractPlainEntryAction(Object entry) {
        if (entry == null) return null;
        if (entry.getClass().getName().endsWith("$PlainTextEntry")) {
            try {
                Field f = PLAIN_ENTRY_ACTION_FIELD;
                if (f == null) {
                    f = entry.getClass().getDeclaredField("compiledAction");
                    f.setAccessible(true);
                    PLAIN_ENTRY_ACTION_FIELD = f;
                }
                return (UnboundEntryAction<?>) f.get(entry);
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError vme) throw vme;
            }
        }
        return null;
    }

    @Nullable
    private static StringTemplate extractMacroEntryTemplate(Object entry) {
        if (entry == null) return null;
        if (entry.getClass().getName().endsWith("$MacroEntry")) {
            try {
                Field f = MACRO_ENTRY_TEMPLATE_FIELD;
                if (f == null) {
                    f = entry.getClass().getDeclaredField("template");
                    f.setAccessible(true);
                    MACRO_ENTRY_TEMPLATE_FIELD = f;
                }
                return (StringTemplate) f.get(entry);
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError vme) throw vme;
            }
        }
        return null;
    }

    //? if <26.4 {
    //@Nullable
    //private static Object extractMacroEntryCompilationContext(Object entry) {
    //    if (entry == null) return null;
    //    if (entry.getClass().getName().endsWith("$MacroEntry")) {
    //        try {
    //            Field f = MACRO_ENTRY_COMP_CTX_FIELD;
    //            if (f == null) {
    //                f = entry.getClass().getDeclaredField("compilationContext");
    //                f.setAccessible(true);
    //                MACRO_ENTRY_COMP_CTX_FIELD = f;
    //            }
    //            return f.get(entry);
    //        } catch (Throwable t) {
    //            if (t instanceof VirtualMachineError vme) throw vme;
    //        }
    //    }
    //    return null;
    //}
    //? }

    private static Field declaredField(Class<?> cls, String name) {
        try {
            Field f = cls.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    private static final Field BUILD_CONTEXTS_COMMAND_FIELD = declaredField(BuildContexts.class, "command");
    private static final Field BUILD_CONTEXTS_INPUT_FIELD = declaredField(BuildContexts.class, "commandInput");
    private static final Field MACRO_ENTRIES_FIELD = declaredField(MacroFunction.class, "entries");
    private static volatile Field PLAIN_ENTRY_ACTION_FIELD;
    private static volatile Field MACRO_ENTRY_TEMPLATE_FIELD;
    //? if <26.4 {
    //private static volatile Field MACRO_ENTRY_COMP_CTX_FIELD;
    //? }
    //? if >=26.4 {
    private static final Field COMMAND_BOX_DISPATCHER_FIELD = declaredField(CommandBox.class, "dispatcher");
    //? }
}
