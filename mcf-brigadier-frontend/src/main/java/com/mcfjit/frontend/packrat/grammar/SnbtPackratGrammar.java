package com.mcfjit.frontend.packrat.grammar;

import com.mcfjit.frontend.packrat.core.Atom;
import com.mcfjit.frontend.packrat.core.Dictionary;
import com.mcfjit.frontend.packrat.core.Grammar;
import com.mcfjit.frontend.packrat.core.NamedRule;
import com.mcfjit.frontend.packrat.core.Rule;
import com.mcfjit.frontend.packrat.core.StringTerms;
import com.mcfjit.frontend.packrat.core.Term;
import com.mcfjit.frontend.packrat.core.TrackedInput;
import com.mcfjit.ir.model.NbtValue;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Pure structural Packrat splitter for Minecraft SNBT backed by {@link SnbtHostOps} compile-time
 * leaf freezing.
 * <p>
 * Packrat splits ONLY container structure (compounds {@code {...}}, lists {@code [...]}, typed
 * arrays {@code [B;...]}, {@code [I;...]}, {@code [L;...]}), quoted strings ({@code "..."} /
 * {@code '...'}), and raw atomic leaf slices (including balanced {@code ident(...)} builtin calls
 * when {@link SnbtHostOps#supportsBuiltinOps()} is enabled). Every static leaf and static quoted
 * string is delegated ONCE at parse/compile time to {@link SnbtHostOps} and frozen inside Packrat's
 * {@link com.mcfjit.frontend.packrat.core.MemoEntry} / Tier-4 {@code FrozenConst}.
 * <p>
 * Every compound entry ({@code key : value}), list element, typed-array element, quoted string,
 * and atomic leaf is an independently memoized {@link NamedRule}, preserving O(1) cross-edit
 * sibling reuse (e.g. 49/50 untouched compound entries) and Tier-4 partial-composite IR lifting
 * ({@code MacroTemplateCompound}, {@code MacroTemplateList}, localized quoted-string interpolation,
 * and unboxed {@code NBT_NUMBER} holes).
 */
public final class SnbtPackratGrammar {

    /**
     * Standalone SNBT syntax dialect shorthand mapping onto built-in {@link SnbtHostOps}
     * implementations (for Minecraft-free tests and callers without a live {@code TagParser}).
     */
    public enum Dialect {
        COMPAT,
        LEGACY_1_21_1,
        SNBT_2
    }

    public static final Atom<NbtValue> SNBT_VALUE = Atom.of("snbt:value");
    public static final Atom<NbtValue.NbtCompound> SNBT_COMPOUND = Atom.of("snbt:compound");
    public static final Atom<Map.Entry<String, NbtValue>> SNBT_COMPOUND_ENTRY = Atom.of("snbt:compound_entry");
    public static final Atom<NbtValue> SNBT_TYPED_ARRAY = Atom.of("snbt:typed_array");
    public static final Atom<NbtValue.NbtList> SNBT_LIST = Atom.of("snbt:list");
    public static final Atom<String> SNBT_KEY = Atom.of("snbt:key");
    public static final Atom<String> SNBT_QUOTED_STRING = Atom.of("snbt:quoted_string");
    public static final Atom<NbtValue> SNBT_LEAF = Atom.of("snbt:leaf");

    private static final Atom<String> SNBT_UNQUOTED_KEY = Atom.of("snbt:unquoted_key");
    private static final Atom<NbtValue> SNBT_BYTE_ARRAY_ELEM = Atom.of("snbt:byte_array_elem");
    private static final Atom<NbtValue> SNBT_INT_ARRAY_ELEM = Atom.of("snbt:int_array_elem");
    private static final Atom<NbtValue> SNBT_LONG_ARRAY_ELEM = Atom.of("snbt:long_array_elem");
    private static final Atom<List<Map.Entry<String, NbtValue>>> COMPOUND_ENTRIES = Atom.of("snbt:compound_entries");
    private static final Atom<List<NbtValue>> LIST_ELEMENTS = Atom.of("snbt:list_elements");
    private static final Atom<Character> ARRAY_KIND = Atom.of("snbt:array_kind");
    private static final Atom<List<NbtValue>> ARRAY_ELEMENTS = Atom.of("snbt:array_elements");
    private static final Atom<NbtValue> TOP_VALUE = Atom.of("snbt:top_value");
    private static final Atom<NbtValue.NbtCompound> TOP_COMPOUND = Atom.of("snbt:top_compound");

    private SnbtPackratGrammar() {
    }

    /** Returns {@code true} iff {@code c} is an SNBT unquoted leaf character ({@code [0-9A-Za-z_.+-]}). */
    public static boolean isUnquotedChar(char c) {
        return GrammarSupport.isUnquotedChar(c);
    }

    /** Handles to the installed SNBT rules in a {@link Dictionary}. */
    public record SnbtRules<S extends TrackedInput>(
            NamedRule<S, NbtValue> valueRule,
            NamedRule<S, NbtValue.NbtCompound> compoundRule,
            NamedRule<S, Map.Entry<String, NbtValue>> compoundEntryRule,
            NamedRule<S, NbtValue> typedArrayRule,
            NamedRule<S, NbtValue.NbtList> listRule,
            NamedRule<S, String> keyRule,
            NamedRule<S, String> quotedStringRule,
            NamedRule<S, NbtValue> leafRule
    ) {
    }

    /** Maps a standalone {@link Dialect} to its corresponding zero-dependency {@link SnbtHostOps}. */
    public static SnbtHostOps hostOpsForDialect(Dialect dialect) {
        Objects.requireNonNull(dialect, "dialect");
        return switch (dialect) {
            case COMPAT -> SnbtHostOps.STANDALONE_COMPAT;
            case LEGACY_1_21_1 -> SnbtHostOps.STANDALONE_LEGACY;
            case SNBT_2 -> SnbtHostOps.STANDALONE_SNBT2;
        };
    }

    /**
     * Installs (idempotently) all SNBT rules using {@link SnbtHostOps#STANDALONE_COMPAT}.
     * Installed rules do not consume surrounding whitespace or EOF so they compose cleanly inside
     * parent grammars (selectors, NBT paths, block states, commands).
     */
    public static <S extends TrackedInput> SnbtRules<S> install(Dictionary<S> dict) {
        return install(dict, SnbtHostOps.STANDALONE_COMPAT);
    }

    /**
     * Installs (idempotently) all SNBT rules for the specified standalone {@link Dialect}.
     */
    public static <S extends TrackedInput> SnbtRules<S> install(Dictionary<S> dict, Dialect dialect) {
        return install(dict, hostOpsForDialect(dialect));
    }

    /**
     * Installs (idempotently) all SNBT structural-splitter rules backed by {@code hostOps}.
     */
    public static <S extends TrackedInput> SnbtRules<S> install(Dictionary<S> dict, SnbtHostOps hostOps) {
        Objects.requireNonNull(dict, "dict");
        Objects.requireNonNull(hostOps, "hostOps");
        if (GrammarSupport.isBound(dict, SNBT_VALUE)) {
            return new SnbtRules<>(
                    dict.getOrThrow(SNBT_VALUE),
                    dict.getOrThrow(SNBT_COMPOUND),
                    dict.getOrThrow(SNBT_COMPOUND_ENTRY),
                    dict.getOrThrow(SNBT_TYPED_ARRAY),
                    dict.getOrThrow(SNBT_LIST),
                    dict.getOrThrow(SNBT_KEY),
                    dict.getOrThrow(SNBT_QUOTED_STRING),
                    dict.getOrThrow(SNBT_LEAF)
            );
        }

        final boolean allowTrailingCommas = hostOps.allowsTrailingCommas();
        final boolean allowEmptyKey = hostOps.allowsEmptyCompoundKey();
        final boolean allowHeaderWs = hostOps.allowsTypedArrayHeaderWhitespace();

        NamedRule<S, NbtValue> valueFwd = dict.forward(SNBT_VALUE);
        NamedRule<S, NbtValue.NbtCompound> compoundFwd = dict.forward(SNBT_COMPOUND);
        NamedRule<S, NbtValue> typedArrayFwd = dict.forward(SNBT_TYPED_ARRAY);
        NamedRule<S, NbtValue.NbtList> listFwd = dict.forward(SNBT_LIST);

        Term<S> ws = StringTerms.whitespace();
        Term<S> commaSep = Term.sequence(ws, StringTerms.character(','), ws);

        NamedRule<S, String> quotedStringRule = dict.put(SNBT_QUOTED_STRING, snbtQuotedStringRule(hostOps));
        NamedRule<S, String> unquotedKeyRule = dict.put(
                SNBT_UNQUOTED_KEY,
                StringTerms.charsWhile(GrammarSupport::isUnquotedChar, 1)
        );
        NamedRule<S, NbtValue> leafRule = dict.put(SNBT_LEAF, snbtLeafRule(hostOps));

        NamedRule<S, NbtValue> byteArrayElemRule = dict.put(
                SNBT_BYTE_ARRAY_ELEM, snbtTypedArrayElementRule('B', hostOps));
        NamedRule<S, NbtValue> intArrayElemRule = dict.put(
                SNBT_INT_ARRAY_ELEM, snbtTypedArrayElementRule('I', hostOps));
        NamedRule<S, NbtValue> longArrayElemRule = dict.put(
                SNBT_LONG_ARRAY_ELEM, snbtTypedArrayElementRule('L', hostOps));

        NamedRule<S, String> keyRule = dict.put(
                SNBT_KEY,
                Term.alternative(
                        Term.named(quotedStringRule, SNBT_KEY),
                        Term.named(unquotedKeyRule, SNBT_KEY)
                ),
                scope -> {
                    String key = scope.getOrThrow(SNBT_KEY);
                    return (!allowEmptyKey && key.isEmpty()) ? null : key;
                }
        );

        NamedRule<S, Map.Entry<String, NbtValue>> compoundEntryRule = dict.put(
                SNBT_COMPOUND_ENTRY,
                Term.sequence(
                        Term.named(keyRule),
                        ws,
                        StringTerms.character(':'),
                        ws,
                        Term.named(valueFwd)
                ),
                scope -> Map.entry(scope.getOrThrow(SNBT_KEY), scope.getOrThrow(SNBT_VALUE))
        );

        NamedRule<S, NbtValue.NbtCompound> compoundRule = dict.put(
                SNBT_COMPOUND,
                Term.sequence(
                        StringTerms.character('{'),
                        ws,
                        Term.repeatedWithSeparator(compoundEntryRule, COMPOUND_ENTRIES, commaSep, 0, allowTrailingCommas),
                        ws,
                        StringTerms.character('}')
                ),
                scope -> {
                    NbtValue.NbtCompound cmp = new NbtValue.NbtCompound();
                    for (Map.Entry<String, NbtValue> e : scope.getOrThrow(COMPOUND_ENTRIES)) {
                        cmp.put(e.getKey(), e.getValue());
                    }
                    return cmp;
                }
        );

        Term<S> headerWs = allowHeaderWs ? ws : Term.empty();
        NamedRule<S, NbtValue> typedArrayRule = dict.put(
                SNBT_TYPED_ARRAY,
                Term.sequence(
                        StringTerms.character('['),
                        headerWs,
                        Term.alternative(
                                Term.sequence(
                                        StringTerms.character('B'),
                                        headerWs,
                                        StringTerms.character(';'),
                                        ws,
                                        Term.repeatedWithSeparator(
                                                byteArrayElemRule, ARRAY_ELEMENTS, commaSep, 0, allowTrailingCommas),
                                        Term.marker(ARRAY_KIND, 'B')
                                ),
                                Term.sequence(
                                        StringTerms.character('I'),
                                        headerWs,
                                        StringTerms.character(';'),
                                        ws,
                                        Term.repeatedWithSeparator(
                                                intArrayElemRule, ARRAY_ELEMENTS, commaSep, 0, allowTrailingCommas),
                                        Term.marker(ARRAY_KIND, 'I')
                                ),
                                Term.sequence(
                                        StringTerms.character('L'),
                                        headerWs,
                                        StringTerms.character(';'),
                                        ws,
                                        Term.repeatedWithSeparator(
                                                longArrayElemRule, ARRAY_ELEMENTS, commaSep, 0, allowTrailingCommas),
                                        Term.marker(ARRAY_KIND, 'L')
                                )
                        ),
                        ws,
                        StringTerms.character(']')
                ),
                scope -> hostOps.buildTypedArray(scope.getOrThrow(ARRAY_KIND), scope.getOrThrow(ARRAY_ELEMENTS))
        );

        NamedRule<S, NbtValue.NbtList> listRule = dict.put(
                SNBT_LIST,
                Term.sequence(
                        StringTerms.character('['),
                        ws,
                        Term.repeatedWithSeparator(valueFwd, LIST_ELEMENTS, commaSep, 0, allowTrailingCommas),
                        ws,
                        StringTerms.character(']')
                ),
                scope -> {
                    NbtValue built = hostOps.buildList(scope.getOrThrow(LIST_ELEMENTS));
                    return (built instanceof NbtValue.NbtList l && l.typedArrayKind() == 0) ? l : null;
                }
        );

        NamedRule<S, NbtValue> valueRule = dict.put(
                SNBT_VALUE,
                Term.alternative(
                        Term.named(compoundFwd, SNBT_COMPOUND),
                        Term.named(typedArrayFwd, SNBT_TYPED_ARRAY),
                        Term.named(listFwd, SNBT_LIST),
                        Term.named(quotedStringRule, SNBT_QUOTED_STRING),
                        Term.named(leafRule, SNBT_LEAF)
                ),
                scope -> {
                    NbtValue.NbtCompound cmp = scope.get(SNBT_COMPOUND);
                    if (cmp != null) return cmp;
                    NbtValue arr = scope.get(SNBT_TYPED_ARRAY);
                    if (arr != null) return arr;
                    NbtValue.NbtList list = scope.get(SNBT_LIST);
                    if (list != null) return list;
                    String q = scope.get(SNBT_QUOTED_STRING);
                    if (q != null) return new NbtValue.NbtString(q);
                    return scope.getOrThrow(SNBT_LEAF);
                }
        );

        return new SnbtRules<>(
                valueRule,
                compoundRule,
                compoundEntryRule,
                typedArrayRule,
                listRule,
                keyRule,
                quotedStringRule,
                leafRule
        );
    }

    /** Creates a standalone full-input grammar for any SNBT {@link NbtValue}. */
    public static <S extends TrackedInput> Grammar<S, NbtValue> createValueGrammar() {
        return createValueGrammar(SnbtHostOps.STANDALONE_COMPAT);
    }

    /** Creates a standalone full-input grammar for any SNBT {@link NbtValue} using the given {@link Dialect}. */
    public static <S extends TrackedInput> Grammar<S, NbtValue> createValueGrammar(Dialect dialect) {
        return createValueGrammar(hostOpsForDialect(dialect));
    }

    /** Creates a standalone full-input grammar for any SNBT {@link NbtValue} backed by {@code hostOps}. */
    public static <S extends TrackedInput> Grammar<S, NbtValue> createValueGrammar(SnbtHostOps hostOps) {
        Dictionary<S> dict = new Dictionary<>();
        SnbtRules<S> rules = install(dict, hostOps);
        NamedRule<S, NbtValue> top = dict.put(
                TOP_VALUE,
                Term.sequence(
                        StringTerms.whitespace(),
                        Term.named(rules.valueRule(), TOP_VALUE),
                        StringTerms.whitespace(),
                        StringTerms.eof()
                ),
                scope -> scope.getOrThrow(TOP_VALUE)
        );
        return new Grammar<>(dict, top);
    }

    /** Creates a standalone full-input grammar specifically for an SNBT {@link NbtValue.NbtCompound}. */
    public static <S extends TrackedInput> Grammar<S, NbtValue.NbtCompound> createCompoundGrammar() {
        return createCompoundGrammar(SnbtHostOps.STANDALONE_COMPAT);
    }

    /** Creates a standalone full-input grammar for an SNBT {@link NbtValue.NbtCompound} using the given {@link Dialect}. */
    public static <S extends TrackedInput> Grammar<S, NbtValue.NbtCompound> createCompoundGrammar(Dialect dialect) {
        return createCompoundGrammar(hostOpsForDialect(dialect));
    }

    /** Creates a standalone full-input grammar for an SNBT {@link NbtValue.NbtCompound} backed by {@code hostOps}. */
    public static <S extends TrackedInput> Grammar<S, NbtValue.NbtCompound> createCompoundGrammar(SnbtHostOps hostOps) {
        Dictionary<S> dict = new Dictionary<>();
        SnbtRules<S> rules = install(dict, hostOps);
        NamedRule<S, NbtValue.NbtCompound> top = dict.put(
                TOP_COMPOUND,
                Term.sequence(
                        StringTerms.whitespace(),
                        Term.named(rules.compoundRule(), TOP_COMPOUND),
                        StringTerms.whitespace(),
                        StringTerms.eof()
                ),
                scope -> scope.getOrThrow(TOP_COMPOUND)
        );
        return new Grammar<>(dict, top);
    }

    // ---- Pure Structural Scanners Delegating Leaf Freezing to SnbtHostOps ----

    /**
     * Structurally frames a single- or double-quoted SNBT string (handling backslash escapes so
     * escaped quotes do not terminate framing early) and delegates the raw slice to
     * {@link SnbtHostOps#parseQuotedString(String)}.
     */
    private static <S extends TrackedInput> Rule<S, String> snbtQuotedStringRule(SnbtHostOps hostOps) {
        return Rule.startingWith(new char[]{'"', '\''}, true, state -> {
            S input = state.input();
            if (!input.canRead()) {
                return null;
            }
            char quote = input.peek();
            if (quote != '"' && quote != '\'') {
                return null;
            }
            int start = input.cursor();
            input.skip();
            while (input.canRead()) {
                char c = input.read();
                if (c == '\\') {
                    if (!input.canRead()) {
                        input.setCursor(start);
                        return null;
                    }
                    input.skip();
                } else if (c == quote) {
                    String rawSlice = input.substring(start, input.cursor());
                    NbtValue parsed = hostOps.parseQuotedString(rawSlice);
                    if (parsed instanceof NbtValue.NbtString ns) {
                        return ns.value();
                    }
                    input.setCursor(start);
                    return null;
                }
            }
            input.setCursor(start);
            return null;
        });
    }

    /**
     * Structurally scans one raw atomic non-container, non-quoted leaf slice (plus balanced
     * {@code (...)} builtin-operation arguments when {@link SnbtHostOps#supportsBuiltinOps()} is true)
     * and delegates leaf parsing/freezing ONCE to {@link SnbtHostOps#parseLeaf(String)}.
     */
    private static <S extends TrackedInput> Rule<S, NbtValue> snbtLeafRule(SnbtHostOps hostOps) {
        final boolean supportsBuiltins = hostOps.supportsBuiltinOps();
        return state -> {
            S input = state.input();
            int start = input.cursor();
            String rawSlice = scanLeafSlice(input, supportsBuiltins);
            if (rawSlice == null) {
                return null;
            }
            NbtValue parsed = hostOps.parseLeaf(rawSlice);
            if (parsed == null) {
                input.setCursor(start);
                return null;
            }
            return parsed;
        };
    }

    /**
     * Structurally scans one raw typed-array element slice and delegates to
     * {@link SnbtHostOps#parseTypedArrayElement(char, String)}.
     */
    private static <S extends TrackedInput> Rule<S, NbtValue> snbtTypedArrayElementRule(
            char arrayType,
            SnbtHostOps hostOps
    ) {
        return state -> {
            S input = state.input();
            int start = input.cursor();
            String rawSlice = scanLeafSlice(input, false);
            if (rawSlice == null) {
                return null;
            }
            NbtValue parsed = hostOps.parseTypedArrayElement(arrayType, rawSlice);
            if (parsed == null) {
                input.setCursor(start);
                return null;
            }
            return parsed;
        };
    }

    /**
     * Scans a raw atomic SNBT leaf token starting at {@code input.cursor()}:
     * stops cleanly at structural delimiters ({@code ,}, {@code }}, {@code ]}, {@code :},
     * whitespace, quotes, brackets) without splitting inside balanced {@code (...)} builtin calls
     * (or quoted strings nested inside those parens) when {@code allowBuiltinCall} is true.
     * Restores {@code input}'s cursor and returns {@code null} on empty or unterminated input.
     */
    private static String scanLeafSlice(TrackedInput input, boolean allowBuiltinCall) {
        if (!input.canRead()) {
            return null;
        }
        char first = input.peek();
        if (!GrammarSupport.isUnquotedChar(first)) {
            return null;
        }
        int start = input.cursor();
        input.skip();
        while (input.canRead() && GrammarSupport.isUnquotedChar(input.peek())) {
            input.skip();
        }
        if (allowBuiltinCall && input.canRead() && input.peek() == '(') {
            if (!scanBalancedParens(input)) {
                input.setCursor(start);
                return null;
            }
        }
        return input.substring(start, input.cursor());
    }

    /**
     * Scans balanced {@code (...)} starting at {@code '('}, respecting single- and double-quoted
     * strings with backslash escapes inside the parentheses so delimiters like {@code ')'} inside
     * string arguments never prematurely terminate the call.
     */
    private static boolean scanBalancedParens(TrackedInput input) {
        int depth = 0;
        while (input.canRead()) {
            char c = input.read();
            if (c == '"' || c == '\'') {
                if (!skipQuotedInParens(input, c)) {
                    return false;
                }
            } else if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth == 0) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean skipQuotedInParens(TrackedInput input, char quote) {
        while (input.canRead()) {
            char c = input.read();
            if (c == '\\') {
                if (!input.canRead()) {
                    return false;
                }
                input.skip();
            } else if (c == quote) {
                return true;
            }
        }
        return false;
    }
}
