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
import com.mcfjit.ir.model.IrFunction;
import com.mcfjit.ir.model.ObjectiveKind;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.context.ContextChain;
import com.mojang.brigadier.context.ParsedCommandNode;
import com.mojang.brigadier.tree.ArgumentCommandNode;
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
            IrFunction lifted = liftMacroFunction(fnId, mf, server, unpacker, opts, polyMacroRegistrar);
            if (lifted != null) {
                return lifted;
            }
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
        List<BrigadierToIrLifter.FunctionEntry<CommandSourceStack>> entries = new ArrayList<>(rawEntries.size());
        IdentityHashMap<EntitySelector, String> capturedSelectors = null;
        int line = 1;
        for (UnboundEntryAction<CommandSourceStack> action : rawEntries) {
            ContextChain<CommandSourceStack> chain = extractContextChain(action);
            if (chain != null) {
                capturedSelectors = captureSelectorsFromChain(chain, capturedSelectors);
                String rawInput = extractCommandInput(action);
                if (rawInput == null) {
                    rawInput = chain.getTopContext().getInput();
                }
                entries.add(new BrigadierToIrLifter.FunctionEntry.PlainCommand<>(chain, action, rawInput, line));
            }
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
                if (es instanceof RawSelectorAccess rsa) {
                    if (rsa.mcfjit$getRawSelector() == null) {
                        rsa.mcfjit$setRawSelector(slice);
                    }
                } else {
                    if (out == null) out = new IdentityHashMap<>();
                    out.put(es, slice);
                }
            }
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
        if (rawEntries == null) {
            return null;
        }
        CommandDispatcher<?> dispatcher = extractLiveDispatcher(server);
        Object compileSource = createCompileSource(server);

        List<BrigadierToIrLifter.FunctionEntry<Object>> entries = new ArrayList<>(rawEntries.size());
        IdentityHashMap<EntitySelector, String> capturedSelectors = null;
        int line = 1;
        for (Object rawEntry : rawEntries) {
            UnboundEntryAction<?> plainAction = extractPlainEntryAction(rawEntry);
            if (plainAction != null) {
                ContextChain<Object> chain = (ContextChain<Object>) (ContextChain<?>) extractContextChain(plainAction);
                if (chain != null) {
                    capturedSelectors = captureSelectorsFromChain(chain, capturedSelectors);
                    String rawInput = extractCommandInput(plainAction);
                    if (rawInput == null) rawInput = chain.getTopContext().getInput();
                    entries.add(new BrigadierToIrLifter.FunctionEntry.PlainCommand<>(chain, plainAction, rawInput, line));
                }
                line++;
                continue;
            }
            StringTemplate st = extractMacroEntryTemplate(rawEntry);
            if (st != null) {
                String rawTemplate = reconstructRawTemplate(st);
                Optional<TemplateContextChain<Object>> parsed = Optional.empty();
                if (dispatcher != null) {
                    parsed = ((TemplateCommandParser) TEMPLATE_PARSER).parse(
                            (CommandDispatcher<Object>) dispatcher, rawTemplate, compileSource, unpacker);
                }
                if (parsed.isPresent()) {
                    entries.add(new BrigadierToIrLifter.FunctionEntry.TemplateCommand<>(parsed.get(), rawTemplate, line));
                } else {
                    // Structural / keyword macro: register bounded PolymorphicMacroCache if structural var exists
                    if (dispatcher != null && polyMacroRegistrar != null) {
                        Optional<PolymorphicMacroCache<Object>> poly = PolymorphicMacroCache.createAuto(
                                (CommandDispatcher<Object>) dispatcher, rawTemplate, compileSource, unpacker);
                        poly.ifPresent(cache -> polyMacroRegistrar.accept(rawTemplate, cache));
                    }
                    entries.add(new BrigadierToIrLifter.FunctionEntry.DynamicMacroLine<>(rawTemplate, st.variables(), line));
                }
                line++;
            }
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
        if (server == null || server.getFunctions() == null) return null;
        try {
            CommandSourceStack sender = server.getFunctions().getGameLoopSender();
            if (sender == null) return null;
            //? if >=26.4 {
            return ParseContext.of(sender);
            //? } else {
            //return sender;
            //? }
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError vme) throw vme;
            return null;
        }
    }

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
    //? if >=26.4 {
    private static final Field COMMAND_BOX_DISPATCHER_FIELD = declaredField(CommandBox.class, "dispatcher");
    //? }
}
