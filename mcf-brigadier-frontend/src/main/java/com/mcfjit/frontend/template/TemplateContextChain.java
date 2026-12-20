package com.mcfjit.frontend.template;

import com.mcfjit.frontend.McArgUnpacker;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.RedirectModifier;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.context.ContextChain;
import com.mojang.brigadier.context.ParsedArgument;
import com.mojang.brigadier.context.ParsedCommandNode;
import com.mojang.brigadier.context.StringRange;
import com.mojang.brigadier.tree.CommandNode;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Compiled parametric Brigadier command chain produced by {@link TemplateCommandParser} (ADR-1 &amp; ADR-2).
 * <p>
 * Mirrors Brigadier's {@link ContextChain} stage structure (0+ modifier stages followed by 1
 * executable stage), but separates immutable static parsed arguments from per-call dynamic
 * {@link ArgBinder} slots. Calling {@link #instantiate(Object, Map, McArgUnpacker)} constructs
 * a genuine Brigadier {@link ContextChain} backed by zero-{@code HashMap} {@link TemplateArgumentMap}s,
 * ready to execute on any Vanilla or modded {@link Command} / {@code ExecutionContext}.
 */
public final class TemplateContextChain<S> {

    /**
     * Single compiled Brigadier stage (either a redirected modifier stage or the terminal executable stage).
     */
    public static final class TemplateStage<S> {
        private final CommandNode<S> rootNode;
        private final List<ParsedCommandNode<S>> nodes;
        private final Command<S> command;
        private final RedirectModifier<S> redirectModifier;
        private final boolean forks;
        private final StringRange range;
        private final String[] argNames;
        private final ParsedArgument<S, ?>[] staticArgs;
        private final ArgBinder<S>[] dynamicBinders;
        private final int[] keyToDynamicSlot;
        private final TemplateArgumentMap<S> staticMapTemplate;

        @SuppressWarnings("unchecked")
        public TemplateStage(
                CommandNode<S> rootNode,
                List<ParsedCommandNode<S>> nodes,
                Command<S> command,
                RedirectModifier<S> redirectModifier,
                boolean forks,
                StringRange range,
                String[] argNames,
                ParsedArgument<S, ?>[] staticArgs,
                ArgBinder<S>[] dynamicBinders,
                int[] keyToDynamicSlot
        ) {
            this.rootNode = Objects.requireNonNull(rootNode, "rootNode");
            this.nodes = List.copyOf(Objects.requireNonNull(nodes, "nodes"));
            this.command = command;
            this.redirectModifier = redirectModifier;
            this.forks = forks;
            this.range = Objects.requireNonNull(range, "range");
            this.argNames = argNames.clone();
            this.staticArgs = staticArgs.clone();
            this.dynamicBinders = dynamicBinders.clone();
            this.keyToDynamicSlot = keyToDynamicSlot.clone();
            this.staticMapTemplate = TemplateArgumentMap.createTemplate(this.argNames, this.staticArgs, this.keyToDynamicSlot);
        }

        public CommandNode<S> rootNode() { return rootNode; }
        public List<ParsedCommandNode<S>> nodes() { return nodes; }
        public Command<S> command() { return command; }
        public RedirectModifier<S> redirectModifier() { return redirectModifier; }
        public boolean forks() { return forks; }
        public StringRange range() { return range; }
        public int dynamicArgCount() { return dynamicBinders.length; }
        public boolean hasDynamicArgs() { return dynamicBinders.length > 0; }

        public boolean isStaticArg(String name) {
            for (int i = 0; i < argNames.length; i++) {
                if (argNames[i].equals(name)) {
                    return keyToDynamicSlot[i] < 0;
                }
            }
            return false;
        }

        public ParsedArgument<S, ?> staticArg(String name) {
            for (int i = 0; i < argNames.length; i++) {
                if (argNames[i].equals(name)) {
                    return keyToDynamicSlot[i] < 0 ? staticArgs[i] : null;
                }
            }
            return null;
        }

        public ArgBinder<S> dynamicBinder(String name) {
            for (int i = 0; i < argNames.length; i++) {
                if (argNames[i].equals(name)) {
                    int dynIdx = keyToDynamicSlot[i];
                    return dynIdx >= 0 ? dynamicBinders[dynIdx] : null;
                }
            }
            return null;
        }

        public List<ArgBinder<S>> dynamicBinders() {
            return List.of(dynamicBinders);
        }

        /** All static parsed arguments present in this stage (for compile-time effect derivation). */
        public List<ParsedArgument<S, ?>> allStaticArgs() {
            List<ParsedArgument<S, ?>> out = new ArrayList<>(argNames.length);
            for (int i = 0; i < argNames.length; i++) {
                if (keyToDynamicSlot[i] < 0 && staticArgs[i] != null) {
                    out.add(staticArgs[i]);
                }
            }
            return out;
        }

        /**
         * Returns a copy of this stage with every {@link StringRange} (stage range, node ranges,
         * static argument ranges, and dynamic binder ranges) rebased so {@code range.getStart()} becomes {@code 0}.
         * Used when slicing a leaf stage out of an enclosing {@code execute ... run <leaf>} command.
         */
        @SuppressWarnings("unchecked")
        public TemplateStage<S> rebaseToRangeStart() {
            int offset = range.getStart();
            if (offset == 0) return this;
            int delta = -offset;
            List<ParsedCommandNode<S>> shiftedNodes = new ArrayList<>(nodes.size());
            for (ParsedCommandNode<S> pn : nodes) {
                StringRange nr = pn.getRange();
                shiftedNodes.add(new ParsedCommandNode<>(
                        pn.getNode(),
                        new StringRange(Math.max(0, nr.getStart() + delta), Math.max(0, nr.getEnd() + delta))));
            }
            ParsedArgument<S, ?>[] shiftedStatic = new ParsedArgument[staticArgs.length];
            for (int i = 0; i < staticArgs.length; i++) {
                ParsedArgument<S, ?> pa = staticArgs[i];
                if (pa != null) {
                    StringRange ar = pa.getRange();
                    shiftedStatic[i] = new ParsedArgument<>(
                            Math.max(0, ar.getStart() + delta), Math.max(0, ar.getEnd() + delta), pa.getResult());
                }
            }
            ArgBinder<S>[] shiftedBinders = new ArgBinder[dynamicBinders.length];
            for (int i = 0; i < dynamicBinders.length; i++) {
                shiftedBinders[i] = dynamicBinders[i].shiftRange(delta);
            }
            StringRange shiftedRange = new StringRange(0, Math.max(0, range.getEnd() - offset));
            return new TemplateStage<>(
                    rootNode, shiftedNodes, command, redirectModifier, forks,
                    shiftedRange, argNames, shiftedStatic, shiftedBinders, keyToDynamicSlot);
        }

        boolean canUseAllNodes(S source) {
            for (int i = 0, n = nodes.size(); i < n; i++) {
                if (!nodes.get(i).getNode().canUse(source)) {
                    return false;
                }
            }
            return true;
        }

        @SuppressWarnings("unchecked")
        CommandContext<S> instantiate(
                S source,
                String input,
                Map<String, Object> macroArgs,
                McArgUnpacker unpacker,
                CommandContext<S> child
        ) {
            TemplateArgumentMap<S> argMap;
            if (dynamicBinders.length == 0) {
                argMap = staticMapTemplate;
            } else {
                ParsedArgument<S, ?>[] bound = new ParsedArgument[dynamicBinders.length];
                for (int i = 0; i < dynamicBinders.length; i++) {
                    ArgBinder<S> binder = dynamicBinders[i];
                    Object value = binder.bind(source, macroArgs, unpacker);
                    if (value == null) {
                        return null; // Fail closed: caller triggers single-call Vanilla StringTemplate fallback!
                    }
                    bound[i] = new ParsedArgument<>(binder.rangeStart(), binder.rangeEnd(), value);
                }
                argMap = staticMapTemplate.withDynamicValues(bound);
            }
            return new CommandContext<>(
                    source,
                    input,
                    argMap,
                    command,
                    rootNode,
                    nodes,
                    range,
                    child,
                    redirectModifier,
                    forks
            );
        }
    }

    private final List<TemplateStage<S>> modifierStages;
    private final TemplateStage<S> executableStage;
    private final String rawTemplate;
    private final StringTemplateParser.ParsedTemplate parsedTemplate;
    private final List<String> referencedVariables;

    public TemplateContextChain(
            List<TemplateStage<S>> modifierStages,
            TemplateStage<S> executableStage,
            String rawTemplate,
            StringTemplateParser.ParsedTemplate parsedTemplate
    ) {
        this.modifierStages = List.copyOf(Objects.requireNonNull(modifierStages, "modifierStages"));
        this.executableStage = Objects.requireNonNull(executableStage, "executableStage");
        if (executableStage.command() == null) {
            throw new IllegalArgumentException("Executable stage must carry a non-null Command");
        }
        this.rawTemplate = Objects.requireNonNull(rawTemplate, "rawTemplate");
        this.parsedTemplate = Objects.requireNonNull(parsedTemplate, "parsedTemplate");

        Set<String> vars = new LinkedHashSet<>();
        for (TemplateStage<S> st : this.modifierStages) {
            for (ArgBinder<S> b : st.dynamicBinders()) {
                vars.addAll(b.referencedVars());
            }
        }
        for (ArgBinder<S> b : this.executableStage.dynamicBinders()) {
            vars.addAll(b.referencedVars());
        }
        this.referencedVariables = List.copyOf(vars);
    }

    public List<TemplateStage<S>> modifierStages() { return modifierStages; }
    public TemplateStage<S> executableStage() { return executableStage; }
    public String rawTemplate() { return rawTemplate; }
    public StringTemplateParser.ParsedTemplate parsedTemplate() { return parsedTemplate; }
    public List<String> referencedVariables() { return referencedVariables; }

    public int totalStageCount() {
        return modifierStages.size() + 1;
    }

    public boolean hasDynamicArgs() {
        if (executableStage.hasDynamicArgs()) return true;
        for (TemplateStage<S> st : modifierStages) {
            if (st.hasDynamicArgs()) return true;
        }
        return false;
    }

    /**
     * Instantiates a live Brigadier {@link ContextChain} directly from {@code macroArgs} with
     * zero {@code HashMap} allocation and zero full-command re-parsing.
     * <p>
     * Returns {@code null} whenever any dynamic argument is missing, fails its textual-macro
     * injection guard, fails range validation, or fails localized argument parsing — instructing
     * the caller to fall back cleanly to Vanilla {@code StringTemplate} expansion for this call.
     */
    public ContextChain<S> instantiate(S source, Map<String, Object> macroArgs, McArgUnpacker unpacker) {
        Objects.requireNonNull(unpacker, "unpacker");
        if (source != null) {
            for (int i = 0, n = modifierStages.size(); i < n; i++) {
                if (!modifierStages.get(i).canUseAllNodes(source)) {
                    return null;
                }
            }
            if (!executableStage.canUseAllNodes(source)) {
                return null;
            }
        }
        Map<String, Object> args = macroArgs == null ? Map.of() : macroArgs;

        CommandContext<S> execCtx = executableStage.instantiate(source, rawTemplate, args, unpacker, null);
        if (execCtx == null) {
            return null;
        }
        int modCount = modifierStages.size();
        if (modCount == 0) {
            return new ContextChain<>(List.of(), execCtx);
        }
        @SuppressWarnings("unchecked")
        CommandContext<S>[] mods = new CommandContext[modCount];
        CommandContext<S> child = execCtx;
        for (int i = modCount - 1; i >= 0; i--) {
            CommandContext<S> modCtx = modifierStages.get(i).instantiate(source, rawTemplate, args, unpacker, child);
            if (modCtx == null) {
                return null;
            }
            mods[i] = modCtx;
            child = modCtx;
        }
        return new ContextChain<>(List.of(mods), execCtx);
    }
}
