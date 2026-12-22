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
 * Pure-functional, fine-grained Packrat grammar for Minecraft SNBT mirroring Mojang's
 * {@code SnbtGrammar} on {@link Dictionary}, producing {@link NbtValue} instances.
 * <p>
 * Every compound entry ({@code key : value}), list element, typed-array element, string, and
 * numeric/boolean literal is an independently memoized {@link NamedRule}, enabling O(1) cross-edit
 * reuse of unchanged sibling entries when a macro edits a single field inside a large compound.
 */
public final class SnbtPackratGrammar {

    /**
     * SNBT syntax dialect:
     * <ul>
     *   <li>{@link #COMPAT} — standalone default (full escapes, permissive unquoted values &amp; typed arrays).</li>
     *   <li>{@link #LEGACY_1_21_1} — MC &lt;1.21.5 ({@code TagParser}): Brigadier-strict {@code \\} / opening-quote escapes only;
     *       {@code [B;]} requires byte suffixes and {@code [L;]} requires long suffixes.</li>
     *   <li>{@link #SNBT_2} — MC &gt;=1.21.5 / 26.x ({@code SnbtGrammar}): unquoted string values cannot start with
     *       {@code [0-9+-.]} so hex/binary/underscored/unsigned literals ({@code 0xFF}, {@code 0b1010}, {@code 1_000},
     *       {@code 200ub}) are never mis-parsed as {@code StringTag} and fall back cleanly to Vanilla.</li>
     * </ul>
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
    public static final Atom<String> SNBT_UNQUOTED_STRING = Atom.of("snbt:unquoted_string");
    public static final Atom<NbtValue> SNBT_NUMBER_OR_BOOL = Atom.of("snbt:number_or_bool");

    private static final Atom<String> SNBT_UNQUOTED_KEY = Atom.of("snbt:unquoted_key");
    private static final Atom<List<Map.Entry<String, NbtValue>>> COMPOUND_ENTRIES = Atom.of("snbt:compound_entries");
    private static final Atom<List<NbtValue>> LIST_ELEMENTS = Atom.of("snbt:list_elements");
    private static final Atom<Character> ARRAY_KIND = Atom.of("snbt:array_kind");
    private static final Atom<List<NbtValue>> ARRAY_ELEMENTS = Atom.of("snbt:array_elements");
    private static final Atom<NbtValue> TOP_VALUE = Atom.of("snbt:top_value");
    private static final Atom<NbtValue.NbtCompound> TOP_COMPOUND = Atom.of("snbt:top_compound");

    private SnbtPackratGrammar() {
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
            NamedRule<S, String> unquotedStringRule,
            NamedRule<S, NbtValue> numberOrBoolRule
    ) {
    }

    /**
     * Installs (idempotently) all SNBT rules into {@code dict} and returns handles to them.
     * Installed rules do not consume surrounding whitespace or EOF so they compose cleanly inside
     * parent grammars (selectors, NBT paths, block states, commands).
     */
    public static <S extends TrackedInput> SnbtRules<S> install(Dictionary<S> dict) {
        return install(dict, Dialect.COMPAT);
    }

    /**
     * Installs (idempotently) all SNBT rules for the specified {@link Dialect} into {@code dict}
     * and returns handles to them.
     */
    public static <S extends TrackedInput> SnbtRules<S> install(Dictionary<S> dict, Dialect dialect) {
        Objects.requireNonNull(dict, "dict");
        Objects.requireNonNull(dialect, "dialect");
        if (GrammarSupport.isBound(dict, SNBT_VALUE)) {
            return new SnbtRules<>(
                    dict.getOrThrow(SNBT_VALUE),
                    dict.getOrThrow(SNBT_COMPOUND),
                    dict.getOrThrow(SNBT_COMPOUND_ENTRY),
                    dict.getOrThrow(SNBT_TYPED_ARRAY),
                    dict.getOrThrow(SNBT_LIST),
                    dict.getOrThrow(SNBT_KEY),
                    dict.getOrThrow(SNBT_QUOTED_STRING),
                    dict.getOrThrow(SNBT_UNQUOTED_STRING),
                    dict.getOrThrow(SNBT_NUMBER_OR_BOOL)
            );
        }

        NamedRule<S, NbtValue> valueFwd = dict.forward(SNBT_VALUE);
        NamedRule<S, NbtValue.NbtCompound> compoundFwd = dict.forward(SNBT_COMPOUND);
        NamedRule<S, NbtValue> typedArrayFwd = dict.forward(SNBT_TYPED_ARRAY);
        NamedRule<S, NbtValue.NbtList> listFwd = dict.forward(SNBT_LIST);

        Term<S> ws = StringTerms.whitespace();
        Term<S> commaSep = Term.sequence(ws, StringTerms.character(','), ws);

        NamedRule<S, String> quotedStringRule = dict.put(SNBT_QUOTED_STRING, snbtQuotedStringRule(dialect));
        NamedRule<S, String> unquotedKeyRule = dict.put(
                SNBT_UNQUOTED_KEY,
                StringTerms.charsWhile(GrammarSupport::isUnquotedChar, 1)
        );
        NamedRule<S, String> unquotedStringRule = dict.put(
                SNBT_UNQUOTED_STRING,
                dialect == Dialect.SNBT_2
                        ? snbt2UnquotedValueRule()
                        : StringTerms.charsWhile(GrammarSupport::isUnquotedChar, 1)
        );
        NamedRule<S, NbtValue> numberOrBoolRule = dict.put(SNBT_NUMBER_OR_BOOL, snbtNumberOrBoolRule());

        NamedRule<S, String> keyRule = dict.put(
                SNBT_KEY,
                Term.alternative(
                        Term.named(quotedStringRule, SNBT_KEY),
                        Term.named(unquotedKeyRule, SNBT_KEY)
                ),
                scope -> scope.getOrThrow(SNBT_KEY)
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
                        Term.repeatedWithSeparator(compoundEntryRule, COMPOUND_ENTRIES, commaSep, 0, true),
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

        NamedRule<S, NbtValue> typedArrayRule = dict.put(
                SNBT_TYPED_ARRAY,
                Term.sequence(
                        StringTerms.character('['),
                        ws,
                        Term.alternative(
                                Term.sequence(StringTerms.character('B'), Term.marker(ARRAY_KIND, 'B')),
                                Term.sequence(StringTerms.character('I'), Term.marker(ARRAY_KIND, 'I')),
                                Term.sequence(StringTerms.character('L'), Term.marker(ARRAY_KIND, 'L'))
                        ),
                        StringTerms.character(';'),
                        ws,
                        Term.repeatedWithSeparator(numberOrBoolRule, ARRAY_ELEMENTS, commaSep, 0, true),
                        ws,
                        StringTerms.character(']')
                ),
                scope -> buildTypedArray(scope.getOrThrow(ARRAY_KIND), scope.getOrThrow(ARRAY_ELEMENTS), dialect)
        );

        NamedRule<S, NbtValue.NbtList> listRule = dict.put(
                SNBT_LIST,
                Term.sequence(
                        StringTerms.character('['),
                        ws,
                        Term.repeatedWithSeparator(valueFwd, LIST_ELEMENTS, commaSep, 0, true),
                        ws,
                        StringTerms.character(']')
                ),
                scope -> new NbtValue.NbtList(scope.getOrThrow(LIST_ELEMENTS))
        );

        NamedRule<S, NbtValue> valueRule = dict.put(
                SNBT_VALUE,
                Term.alternative(
                        Term.named(compoundFwd, SNBT_COMPOUND),
                        Term.named(typedArrayFwd, SNBT_TYPED_ARRAY),
                        Term.named(listFwd, SNBT_LIST),
                        Term.named(quotedStringRule, SNBT_QUOTED_STRING),
                        Term.named(numberOrBoolRule, SNBT_NUMBER_OR_BOOL),
                        Term.named(unquotedStringRule, SNBT_UNQUOTED_STRING)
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
                    NbtValue num = scope.get(SNBT_NUMBER_OR_BOOL);
                    if (num != null) return num;
                    return new NbtValue.NbtString(scope.getOrThrow(SNBT_UNQUOTED_STRING));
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
                unquotedStringRule,
                numberOrBoolRule
        );
    }

    /** Creates a standalone full-input grammar for any SNBT {@link NbtValue}. */
    public static <S extends TrackedInput> Grammar<S, NbtValue> createValueGrammar() {
        return createValueGrammar(Dialect.COMPAT);
    }

    /** Creates a standalone full-input grammar for any SNBT {@link NbtValue} using the given {@link Dialect}. */
    public static <S extends TrackedInput> Grammar<S, NbtValue> createValueGrammar(Dialect dialect) {
        Dictionary<S> dict = new Dictionary<>();
        SnbtRules<S> rules = install(dict, dialect);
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
        return createCompoundGrammar(Dialect.COMPAT);
    }

    /** Creates a standalone full-input grammar for an SNBT {@link NbtValue.NbtCompound} using the given {@link Dialect}. */
    public static <S extends TrackedInput> Grammar<S, NbtValue.NbtCompound> createCompoundGrammar(Dialect dialect) {
        Dictionary<S> dict = new Dictionary<>();
        SnbtRules<S> rules = install(dict, dialect);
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

    // ---- Rule Helpers ----

    /**
     * SNBT 2.0 unquoted value rule: rejects tokens starting with {@code [0-9+-.]} so hex/binary/underscored/unsigned
     * literals ({@code 0xFF}, {@code 0b1010}, {@code 1_000}, {@code 200ub}) are never mis-parsed as {@code NbtString}.
     */
    private static <S extends TrackedInput> Rule<S, String> snbt2UnquotedValueRule() {
        return state -> {
            S input = state.input();
            if (!input.canRead()) {
                return null;
            }
            char first = input.peek();
            if ((first >= '0' && first <= '9') || first == '+' || first == '-' || first == '.'
                    || !GrammarSupport.isUnquotedChar(first)) {
                return null;
            }
            int start = input.cursor();
            input.skip();
            while (input.canRead() && GrammarSupport.isUnquotedChar(input.peek())) {
                input.skip();
            }
            return input.substring(start, input.cursor());
        };
    }

    private static NbtValue buildTypedArray(char kind, List<NbtValue> elements, Dialect dialect) {
        boolean strictLegacy = (dialect == Dialect.LEGACY_1_21_1);
        if (kind == 'I') {
            int[] ints = new int[elements.size()];
            for (int i = 0; i < elements.size(); i++) {
                NbtValue el = elements.get(i);
                if (el instanceof NbtValue.NbtInt ni) {
                    ints[i] = ni.value();
                } else {
                    return null;
                }
            }
            return new NbtValue.NbtIntArray(ints);
        }
        if (kind == 'B') {
            byte[] bytes = new byte[elements.size()];
            for (int i = 0; i < elements.size(); i++) {
                NbtValue el = elements.get(i);
                if (el instanceof NbtValue.NbtByte b) {
                    bytes[i] = b.value();
                } else if (!strictLegacy && el instanceof NbtValue.NbtInt ni
                        && ni.value() >= Byte.MIN_VALUE && ni.value() <= Byte.MAX_VALUE) {
                    bytes[i] = (byte) ni.value();
                } else {
                    return null;
                }
            }
            return NbtValue.NbtList.byteArray(bytes);
        }
        // kind == 'L'
        long[] longs = new long[elements.size()];
        for (int i = 0; i < elements.size(); i++) {
            NbtValue el = elements.get(i);
            if (el instanceof NbtValue.NbtLong l) {
                longs[i] = l.value();
            } else if (!strictLegacy && el instanceof NbtValue.NbtInt ni) {
                longs[i] = ni.value();
            } else {
                return null;
            }
        }
        return NbtValue.NbtList.longArray(longs);
    }

    /**
     * SNBT single- or double-quoted string with strict dialect escape validation.
     * In {@link Dialect#LEGACY_1_21_1}, accepts ONLY {@code \\} and opening-quote escape ({@code \"} / {@code \'}).
     */
    private static <S extends TrackedInput> Rule<S, String> snbtQuotedStringRule(Dialect dialect) {
        final boolean legacyEscapes = (dialect == Dialect.LEGACY_1_21_1);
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
            StringBuilder sb = new StringBuilder();
            while (input.canRead()) {
                char c = input.read();
                if (c == '\\') {
                    if (!input.canRead()) {
                        input.setCursor(start);
                        return null;
                    }
                    char esc = input.read();
                    if (legacyEscapes) {
                        if (esc == '\\' || esc == quote) {
                            sb.append(esc);
                        } else {
                            input.setCursor(start);
                            return null;
                        }
                        continue;
                    }
                    switch (esc) {
                        case '\\', '"', '\'' -> sb.append(esc);
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 's' -> sb.append(' ');
                        case 'x' -> {
                            int cp = readHexEscape(input, 2);
                            if (cp < 0) {
                                input.setCursor(start);
                                return null;
                            }
                            sb.append((char) cp);
                        }
                        case 'u' -> {
                            int cp = readHexEscape(input, 4);
                            if (cp < 0) {
                                input.setCursor(start);
                                return null;
                            }
                            sb.append((char) cp);
                        }
                        default -> {
                            input.setCursor(start);
                            return null;
                        }
                    }
                } else if (c == quote) {
                    return sb.toString();
                } else {
                    sb.append(c);
                }
            }
            input.setCursor(start);
            return null;
        });
    }

    private static int readHexEscape(TrackedInput input, int count) {
        int val = 0;
        for (int i = 0; i < count; i++) {
            if (!input.canRead()) {
                return -1;
            }
            int d = GrammarSupport.hexDigit(input.read());
            if (d < 0) {
                return -1;
            }
            val = (val << 4) | d;
        }
        return val;
    }

    /**
     * Parses a strict SNBT numeric literal or boolean ({@code true}/{@code false}) bounded by a
     * non-unquoted-string character. Out-of-range or malformed tokens return {@code null} so the
     * grammar falls through to {@code unquotedString}.
     */
    private static <S extends TrackedInput> Rule<S, NbtValue> snbtNumberOrBoolRule() {
        return state -> {
            S input = state.input();
            if (!input.canRead()) {
                return null;
            }
            char first = input.peek();
            if (!((first >= '0' && first <= '9')
                    || first == '-' || first == '+' || first == '.'
                    || first == 't' || first == 'f')) {
                return null;
            }
            int start = input.cursor();
            while (input.canRead() && GrammarSupport.isUnquotedChar(input.peek())) {
                input.skip();
            }
            int end = input.cursor();
            String token = input.substring(start, end);
            NbtValue parsed = parseStrictNumberOrBool(token);
            if (parsed == null) {
                input.setCursor(start);
                return null;
            }
            return parsed;
        };
    }

    private static NbtValue parseStrictNumberOrBool(String token) {
        int len = token.length();
        if (len == 0) {
            return null;
        }
        if (token.equals("true")) {
            return NbtValue.NbtByte.of(true);
        }
        if (token.equals("false")) {
            return NbtValue.NbtByte.of(false);
        }

        char last = token.charAt(len - 1);
        try {
            if (last == 'b' || last == 'B') {
                String body = token.substring(0, len - 1);
                if (!isSignedIntLiteral(body)) return null;
                return new NbtValue.NbtByte(Byte.parseByte(body));
            }
            if (last == 's' || last == 'S') {
                String body = token.substring(0, len - 1);
                if (!isSignedIntLiteral(body)) return null;
                return new NbtValue.NbtShort(Short.parseShort(body));
            }
            if (last == 'l' || last == 'L') {
                String body = token.substring(0, len - 1);
                if (!isSignedIntLiteral(body)) return null;
                return new NbtValue.NbtLong(Long.parseLong(body));
            }
            if (last == 'f' || last == 'F') {
                String body = token.substring(0, len - 1);
                if (!isFloatBody(body, false)) return null;
                float v = Float.parseFloat(body);
                return Float.isFinite(v) ? new NbtValue.NbtFloat(v) : null;
            }
            if (last == 'd' || last == 'D') {
                String body = token.substring(0, len - 1);
                if (!isFloatBody(body, false)) return null;
                double v = Double.parseDouble(body);
                return Double.isFinite(v) ? new NbtValue.NbtDouble(v) : null;
            }
            if (isSignedIntLiteral(token)) {
                return new NbtValue.NbtInt(Integer.parseInt(token));
            }
            if (isFloatBody(token, true)) {
                double v = Double.parseDouble(token);
                return Double.isFinite(v) ? new NbtValue.NbtDouble(v) : null;
            }
        } catch (NumberFormatException ignored) {
            return null;
        }
        return null;
    }

    private static boolean isSignedIntLiteral(String s) {
        int len = s.length();
        if (len == 0) return false;
        int i = 0;
        char c0 = s.charAt(0);
        if (c0 == '+' || c0 == '-') {
            i = 1;
            if (i == len) return false;
        }
        for (; i < len; i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    private static boolean isFloatBody(String s, boolean requireDotOrExp) {
        int len = s.length();
        if (len == 0) return false;
        int i = 0;
        char c0 = s.charAt(0);
        if (c0 == '+' || c0 == '-') {
            i = 1;
            if (i == len) return false;
        }
        int intDigits = 0;
        while (i < len && s.charAt(i) >= '0' && s.charAt(i) <= '9') {
            intDigits++;
            i++;
        }
        boolean hasDot = false;
        int fracDigits = 0;
        if (i < len && s.charAt(i) == '.') {
            hasDot = true;
            i++;
            while (i < len && s.charAt(i) >= '0' && s.charAt(i) <= '9') {
                fracDigits++;
                i++;
            }
        }
        if (intDigits == 0 && fracDigits == 0) {
            return false;
        }
        boolean hasExp = false;
        if (i < len && (s.charAt(i) == 'e' || s.charAt(i) == 'E')) {
            hasExp = true;
            i++;
            if (i < len && (s.charAt(i) == '+' || s.charAt(i) == '-')) {
                i++;
            }
            int expDigits = 0;
            while (i < len && s.charAt(i) >= '0' && s.charAt(i) <= '9') {
                expDigits++;
                i++;
            }
            if (expDigits == 0) {
                return false;
            }
        }
        if (i != len) {
            return false;
        }
        return !requireDotOrExp || hasDot || hasExp;
    }
}
