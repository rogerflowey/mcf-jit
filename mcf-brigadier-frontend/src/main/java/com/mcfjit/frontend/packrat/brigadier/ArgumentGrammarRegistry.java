package com.mcfjit.frontend.packrat.brigadier;

import com.mcfjit.frontend.McArgUnpacker;
import com.mcfjit.frontend.packrat.core.Atom;
import com.mcfjit.frontend.packrat.core.Dictionary;
import com.mcfjit.frontend.packrat.core.NamedRule;
import com.mcfjit.frontend.packrat.core.Rule;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.FloatArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.LongArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;

/**
 * Extensible registry mapping Brigadier {@link ArgumentType}s to memoizable Packrat
 * {@link NamedRule}s inside a projector's {@link Dictionary}.
 * <p>
 * Resolution order for each {@link ArgumentType}:
 * <ol>
 *   <li>Custom {@link ArgumentRuleFactory} instances registered via {@link #register(ArgumentRuleFactory)}
 *       or {@link #registerFirst(ArgumentRuleFactory)}.</li>
 *   <li>Built-in native Packrat rules for all 6 standard Brigadier scalar/string types
 *       ({@link IntegerArgumentType}, {@link LongArgumentType}, {@link DoubleArgumentType},
 *       {@link FloatArgumentType}, {@link BoolArgumentType}, {@link StringArgumentType}),
 *       unwrapping wrappers first via {@link McArgUnpacker#unwrapBrigadierArgumentType(ArgumentType)}
 *       when {@code unpacker != null}.</li>
 *   <li>Universal {@link OpaqueArgumentRule} fallback using {@link ScopedBrigadierReader} for any
 *       unhandled Vanilla or modded {@link ArgumentType}.</li>
 * </ol>
 */
public final class ArgumentGrammarRegistry {

    /**
     * Extensible factory producing a Packrat {@link NamedRule} for a Brigadier {@link ArgumentType},
     * or returning {@code null} if this factory does not handle {@code argType}.
     */
    @FunctionalInterface
    public interface ArgumentRuleFactory {
        <S> NamedRule<CommandTrackedInput<S>, Object> createRule(
                Dictionary<CommandTrackedInput<S>> dict,
                ArgumentType<?> argType,
                McArgUnpacker unpacker
        );
    }

    private final List<ArgumentRuleFactory> customFactories;
    private final boolean includeBuiltins;
    private boolean strictGetStringTaint;

    private final Map<Dictionary<?>, DictRuleCache> dictCaches =
            Collections.synchronizedMap(new WeakHashMap<>());

    public ArgumentGrammarRegistry() {
        this(true, false);
    }

    private ArgumentGrammarRegistry(boolean includeBuiltins, boolean strictGetStringTaint) {
        this.customFactories = new ArrayList<>();
        this.includeBuiltins = includeBuiltins;
        this.strictGetStringTaint = strictGetStringTaint;
    }

    /** Creates a new registry pre-configured with all 6 built-in Brigadier argument factories. */
    public static ArgumentGrammarRegistry createDefault() {
        return new ArgumentGrammarRegistry(true, false);
    }

    /** Creates an empty registry containing no built-in factories (only {@link OpaqueArgumentRule} fallback). */
    public static ArgumentGrammarRegistry empty() {
        return new ArgumentGrammarRegistry(false, false);
    }

    /** Appends a custom {@link ArgumentRuleFactory} (tried before built-ins and fallback). */
    public ArgumentGrammarRegistry register(ArgumentRuleFactory factory) {
        customFactories.add(Objects.requireNonNull(factory, "factory"));
        return this;
    }

    /** Prepends a custom {@link ArgumentRuleFactory} with highest priority. */
    public ArgumentGrammarRegistry registerFirst(ArgumentRuleFactory factory) {
        customFactories.add(0, Objects.requireNonNull(factory, "factory"));
        return this;
    }

    public boolean isStrictGetStringTaint() {
        return strictGetStringTaint;
    }

    public ArgumentGrammarRegistry withStrictGetStringTaint(boolean strictGetStringTaint) {
        this.strictGetStringTaint = strictGetStringTaint;
        return this;
    }

    /**
     * Resolves or creates the Packrat {@link NamedRule} for {@code argType} inside {@code dict}.
     * Deduplicates standard built-in rules by canonical parameter key and arbitrary/opaque
     * {@link ArgumentType} instances by object identity within the same {@link Dictionary}.
     */
    @SuppressWarnings("unchecked")
    public <S> NamedRule<CommandTrackedInput<S>, Object> resolve(
            Dictionary<CommandTrackedInput<S>> dict,
            ArgumentType<?> argType,
            McArgUnpacker unpacker
    ) {
        Objects.requireNonNull(dict, "dict");
        Objects.requireNonNull(argType, "argType");

        DictRuleCache cache = dictCaches.computeIfAbsent(dict, ignored -> new DictRuleCache());
        NamedRule<CommandTrackedInput<S>, Object> byInstance =
                (NamedRule<CommandTrackedInput<S>, Object>) cache.byInstance.get(argType);
        if (byInstance != null) {
            return byInstance;
        }

        // 1. Custom factories (e.g. SNBT, selectors, coordinates)
        for (int i = 0, n = customFactories.size(); i < n; i++) {
            NamedRule<CommandTrackedInput<S>, Object> custom =
                    customFactories.get(i).createRule(dict, argType, unpacker);
            if (custom != null) {
                cache.byInstance.put(argType, custom);
                return custom;
            }
        }

        // 2. Built-in 6 Brigadier ArgumentTypes (after McArgUnpacker unwrapping)
        if (includeBuiltins) {
            ArgumentType<?> unwrapped = unpacker != null ? unpacker.unwrapBrigadierArgumentType(argType) : argType;
            if (unwrapped == null) {
                unwrapped = argType;
            }
            NamedRule<CommandTrackedInput<S>, Object> builtin = resolveBuiltin(dict, cache, unwrapped);
            if (builtin != null) {
                cache.byInstance.put(argType, builtin);
                return builtin;
            }
        }

        // 3. Universal opaque fallback for any unhandled / modded ArgumentType
        String simpleName = argType.getClass().getSimpleName();
        if (simpleName.isEmpty()) {
            simpleName = argType.getClass().getName();
        }
        Atom<Object> opaqueAtom = Atom.of("opaque:" + simpleName + "#" + (cache.nextOpaqueId++));
        NamedRule<CommandTrackedInput<S>, Object> opaque =
                dict.put(opaqueAtom, new OpaqueArgumentRule<>(argType, strictGetStringTaint));
        cache.byInstance.put(argType, opaque);
        return opaque;
    }

    private static <S> NamedRule<CommandTrackedInput<S>, Object> resolveBuiltin(
            Dictionary<CommandTrackedInput<S>> dict,
            DictRuleCache cache,
            ArgumentType<?> argType
    ) {
        if (argType instanceof IntegerArgumentType intType) {
            int min = intType.getMinimum();
            int max = intType.getMaximum();
            Atom<Object> atom = Atom.of("brigadier:int[" + min + "," + max + "]");
            return getOrPutCanonical(dict, cache, atom, integerRule(min, max));
        }
        if (argType instanceof LongArgumentType longType) {
            long min = longType.getMinimum();
            long max = longType.getMaximum();
            Atom<Object> atom = Atom.of("brigadier:long[" + min + "," + max + "]");
            return getOrPutCanonical(dict, cache, atom, longRule(min, max));
        }
        if (argType instanceof DoubleArgumentType doubleType) {
            double min = doubleType.getMinimum();
            double max = doubleType.getMaximum();
            Atom<Object> atom = Atom.of("brigadier:double[" + min + "," + max + "]");
            return getOrPutCanonical(dict, cache, atom, doubleRule(min, max));
        }
        if (argType instanceof FloatArgumentType floatType) {
            float min = floatType.getMinimum();
            float max = floatType.getMaximum();
            Atom<Object> atom = Atom.of("brigadier:float[" + min + "," + max + "]");
            return getOrPutCanonical(dict, cache, atom, floatRule(min, max));
        }
        if (argType instanceof BoolArgumentType) {
            Atom<Object> atom = Atom.of("brigadier:bool");
            return getOrPutCanonical(dict, cache, atom, boolRule());
        }
        if (argType instanceof StringArgumentType strType) {
            StringArgumentType.StringType mode = strType.getType();
            Atom<Object> atom = Atom.of("brigadier:string[" + mode.name() + "]");
            return getOrPutCanonical(dict, cache, atom, stringRule(mode));
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static <S> NamedRule<CommandTrackedInput<S>, Object> getOrPutCanonical(
            Dictionary<CommandTrackedInput<S>> dict,
            DictRuleCache cache,
            Atom<Object> atom,
            Rule<CommandTrackedInput<S>, Object> rule
    ) {
        NamedRule<CommandTrackedInput<S>, Object> existing =
                (NamedRule<CommandTrackedInput<S>, Object>) cache.byAtom.get(atom);
        if (existing != null) {
            return existing;
        }
        NamedRule<CommandTrackedInput<S>, Object> created = dict.put(atom, rule);
        cache.byAtom.put(atom, created);
        return created;
    }

    // ---- Built-in Brigadier Scalar & String Rules (Exact Brigadier 1.3.10 Semantics) ----

    /** Inspectable kind tag for built-in Brigadier scalar/string Packrat rules. */
    public enum BuiltInRuleKind {
        INTEGER,
        LONG,
        DOUBLE,
        FLOAT,
        BOOL,
        SINGLE_WORD,
        QUOTABLE_PHRASE,
        GREEDY_PHRASE
    }

    /** Inspectable wrapper for built-in Brigadier scalar/string rules enabling static analysis. */
    public record BuiltInScalarRule<S>(BuiltInRuleKind kind, Rule<CommandTrackedInput<S>, Object> delegate)
            implements Rule<CommandTrackedInput<S>, Object> {
        public BuiltInScalarRule {
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(delegate, "delegate");
        }

        @Override
        public Object parse(com.mcfjit.frontend.packrat.core.ParseState<CommandTrackedInput<S>> state) {
            return delegate.parse(state);
        }
    }

    public static <S> Rule<CommandTrackedInput<S>, Object> integerRule(int min, int max) {
        return new BuiltInScalarRule<>(BuiltInRuleKind.INTEGER, state -> {
            CommandTrackedInput<S> input = state.input();
            int start = input.cursor();
            while (input.canRead() && StringReader.isAllowedNumber(input.peek())) {
                input.skip();
            }
            int end = input.cursor();
            if (end == start) {
                return null;
            }
            int value;
            try {
                value = Integer.parseInt(input.substring(start, end));
            } catch (NumberFormatException e) {
                input.setCursor(start);
                return null;
            }
            if (value < min || value > max) {
                input.setCursor(start);
                return null;
            }
            return value;
        });
    }

    public static <S> Rule<CommandTrackedInput<S>, Object> longRule(long min, long max) {
        return new BuiltInScalarRule<>(BuiltInRuleKind.LONG, state -> {
            CommandTrackedInput<S> input = state.input();
            int start = input.cursor();
            while (input.canRead() && StringReader.isAllowedNumber(input.peek())) {
                input.skip();
            }
            int end = input.cursor();
            if (end == start) {
                return null;
            }
            long value;
            try {
                value = Long.parseLong(input.substring(start, end));
            } catch (NumberFormatException e) {
                input.setCursor(start);
                return null;
            }
            if (value < min || value > max) {
                input.setCursor(start);
                return null;
            }
            return value;
        });
    }

    public static <S> Rule<CommandTrackedInput<S>, Object> doubleRule(double min, double max) {
        return new BuiltInScalarRule<>(BuiltInRuleKind.DOUBLE, state -> {
            CommandTrackedInput<S> input = state.input();
            int start = input.cursor();
            while (input.canRead() && StringReader.isAllowedNumber(input.peek())) {
                input.skip();
            }
            int end = input.cursor();
            if (end == start) {
                return null;
            }
            double value;
            try {
                value = Double.parseDouble(input.substring(start, end));
            } catch (NumberFormatException e) {
                input.setCursor(start);
                return null;
            }
            if (!Double.isFinite(value) || value < min || value > max) {
                input.setCursor(start);
                return null;
            }
            return value;
        });
    }

    public static <S> Rule<CommandTrackedInput<S>, Object> floatRule(float min, float max) {
        return new BuiltInScalarRule<>(BuiltInRuleKind.FLOAT, state -> {
            CommandTrackedInput<S> input = state.input();
            int start = input.cursor();
            while (input.canRead() && StringReader.isAllowedNumber(input.peek())) {
                input.skip();
            }
            int end = input.cursor();
            if (end == start) {
                return null;
            }
            float value;
            try {
                value = Float.parseFloat(input.substring(start, end));
            } catch (NumberFormatException e) {
                input.setCursor(start);
                return null;
            }
            if (!Float.isFinite(value) || value < min || value > max) {
                input.setCursor(start);
                return null;
            }
            return value;
        });
    }

    public static <S> Rule<CommandTrackedInput<S>, Object> boolRule() {
        return new BuiltInScalarRule<>(BuiltInRuleKind.BOOL, state -> {
            CommandTrackedInput<S> input = state.input();
            int start = input.cursor();
            String token = readBrigadierString(input);
            if (token == null || token.isEmpty()) {
                input.setCursor(start);
                return null;
            }
            if ("true".equals(token)) {
                return Boolean.TRUE;
            }
            if ("false".equals(token)) {
                return Boolean.FALSE;
            }
            input.setCursor(start);
            return null;
        });
    }

    public static <S> Rule<CommandTrackedInput<S>, Object> stringRule(StringArgumentType.StringType mode) {
        Objects.requireNonNull(mode, "mode");
        return switch (mode) {
            case SINGLE_WORD -> new BuiltInScalarRule<>(
                    BuiltInRuleKind.SINGLE_WORD, state -> readUnquotedBrigadierString(state.input()));
            case QUOTABLE_PHRASE -> new BuiltInScalarRule<>(
                    BuiltInRuleKind.QUOTABLE_PHRASE, state -> readBrigadierString(state.input()));
            case GREEDY_PHRASE -> new BuiltInScalarRule<>(BuiltInRuleKind.GREEDY_PHRASE, state -> {
                CommandTrackedInput<S> input = state.input();
                int start = input.cursor();
                // length() records EOF+1 examination without tainting the rule.
                int len = input.length();
                String remaining = input.substring(start, len);
                input.setCursor(len);
                return remaining;
            });
        };
    }

    /** Exact Brigadier {@link StringReader#readUnquotedString()} semantics over tracked input. */
    private static String readUnquotedBrigadierString(CommandTrackedInput<?> input) {
        int start = input.cursor();
        while (input.canRead() && StringReader.isAllowedInUnquotedString(input.peek())) {
            input.skip();
        }
        return input.substring(start, input.cursor());
    }

    /**
     * Exact Brigadier {@link StringReader#readString()} semantics over tracked input:
     * supports unquoted strings as well as single/double-quoted strings where ONLY {@code \\}
     * and the matching quote character are valid escapes.
     */
    private static String readBrigadierString(CommandTrackedInput<?> input) {
        if (!input.canRead()) {
            return "";
        }
        char first = input.peek();
        if (StringReader.isQuotedStringStart(first)) {
            int start = input.cursor();
            input.skip();
            StringBuilder sb = new StringBuilder();
            boolean escaped = false;
            while (input.canRead()) {
                char c = input.read();
                if (escaped) {
                    if (c == first || c == '\\') {
                        sb.append(c);
                        escaped = false;
                    } else {
                        input.setCursor(start);
                        return null;
                    }
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == first) {
                    return sb.toString();
                } else {
                    sb.append(c);
                }
            }
            input.setCursor(start);
            return null;
        }
        return readUnquotedBrigadierString(input);
    }

    private static final class DictRuleCache {
        final IdentityHashMap<ArgumentType<?>, NamedRule<?, ?>> byInstance = new IdentityHashMap<>();
        final Map<Atom<?>, NamedRule<?, ?>> byAtom = new HashMap<>();
        int nextOpaqueId = 0;
    }
}
