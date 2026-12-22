package com.mcfjit.frontend.packrat.grammar;

import com.mcfjit.frontend.packrat.core.Atom;
import com.mcfjit.frontend.packrat.core.Dictionary;
import com.mcfjit.frontend.packrat.core.Grammar;
import com.mcfjit.frontend.packrat.core.NamedRule;
import com.mcfjit.frontend.packrat.core.Rule;
import com.mcfjit.frontend.packrat.core.StringTerms;
import com.mcfjit.frontend.packrat.core.Term;
import com.mcfjit.frontend.packrat.core.TrackedInput;
import com.mcfjit.ir.model.CompiledPath;
import com.mcfjit.ir.model.NbtValue;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Pure-functional, fine-grained Packrat grammar for Minecraft NBT paths mirroring Mojang's
 * {@code NbtPathArgument} with zero {@code net.minecraft.*} imports, reusing
 * {@link SnbtPackratGrammar#install(Dictionary)} for quoted keys and {@code {filter}} compounds.
 * <p>
 * Every path segment ({@link #NBT_PATH_FIRST_SEGMENT}, {@link #NBT_PATH_SEGMENT},
 * {@link #NBT_PATH_FIELD_SEG}, {@link #NBT_PATH_BRACKET}, {@link #NBT_PATH_KEY},
 * {@link #NBT_PATH_INDEX}, and {@link SnbtPackratGrammar#SNBT_COMPOUND}) is an independently
 * memoized {@link NamedRule}, so edits inside {@code players.$(uuid).stats{hp:100}} freeze
 * {@code players} and {@code .stats{hp:100}} and extract ONLY {@code $(uuid)} as a dynamic hole.
 */
public final class NbtPathPackratGrammar {

    public static final Atom<ParsedNbtPath> NBT_PATH = Atom.of("nbt_path:path");
    public static final Atom<PathSegment> NBT_PATH_FIRST_SEGMENT = Atom.of("nbt_path:first_segment");
    public static final Atom<PathSegment> NBT_PATH_SEGMENT = Atom.of("nbt_path:segment");
    public static final Atom<PathSegment> NBT_PATH_FIELD_SEG = Atom.of("nbt_path:field_seg");
    public static final Atom<PathSegment> NBT_PATH_BRACKET = Atom.of("nbt_path:bracket");
    public static final Atom<ParsedKey> NBT_PATH_KEY = Atom.of("nbt_path:key");
    public static final Atom<String> NBT_PATH_UNQUOTED_KEY = Atom.of("nbt_path:unquoted_key");
    public static final Atom<Integer> NBT_PATH_INDEX = Atom.of("nbt_path:index");
    public static final Atom<Boolean> NBT_PATH_ALL_ELEMENTS = Atom.of("nbt_path:all_elements");

    public static final Atom<List<PathSegment>> TAIL_SEGMENTS = Atom.of("nbt_path:tail_segments");
    public static final Atom<NbtValue.NbtCompound> ROOT_FILTER_COMPOUND = Atom.of("nbt_path:root_filter");
    public static final Atom<NbtValue.NbtCompound> FILTER_COMPOUND = Atom.of("nbt_path:filter_compound");
    public static final Atom<String> KEY_QUOTED = Atom.of("nbt_path:key_quoted");
    public static final Atom<String> KEY_UNQUOTED = Atom.of("nbt_path:key_unquoted");
    private static final Atom<String> NBT_PATH_QUOTED_KEY = Atom.of("nbt_path:quoted_key_rule");
    private static final Atom<Boolean> NBT_PATH_TRAILING_DOT = Atom.of("nbt_path:trailing_dot");

    private static final Atom<ParsedNbtPath> TOP_NBT_PATH = Atom.of("nbt_path:top");

    private static final char[] CLOSE_BRACKET_FIRST = {']'};
    private static final char[] DOT_FIRST = {'.'};
    private static final char[] INT_FIRST = {'-', '0', '1', '2', '3', '4', '5', '6', '7', '8', '9'};

    private NbtPathPackratGrammar() {
    }

    /** Parsed compound field key carrying whether it was quoted in source syntax. */
    public record ParsedKey(String key, boolean quoted) {
        public ParsedKey {
            Objects.requireNonNull(key, "key");
        }
    }

    /** Immutable AST of a parsed Vanilla NBT path. */
    public record ParsedNbtPath(List<PathSegment> segments) {
        public ParsedNbtPath {
            segments = List.copyOf(Objects.requireNonNull(segments, "segments"));
            if (segments.isEmpty()) {
                throw new IllegalArgumentException("ParsedNbtPath must contain at least one segment");
            }
        }

        /** Formats this AST back into canonical Vanilla NBT path syntax. */
        public String format() {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < segments.size(); i++) {
                PathSegment seg = segments.get(i);
                switch (seg) {
                    case PathSegment.RootFilter rf -> rf.filter().appendSnbt(sb);
                    case PathSegment.FieldKey fk -> {
                        if (i > 0) sb.append('.');
                        appendFormattedKey(sb, fk.key(), fk.quoted());
                    }
                    case PathSegment.MatchObject mo -> {
                        if (i > 0) sb.append('.');
                        appendFormattedKey(sb, mo.key(), mo.quoted());
                        mo.filter().appendSnbt(sb);
                    }
                    case PathSegment.IndexedElement ie -> sb.append('[').append(ie.index()).append(']');
                    case PathSegment.AllElements ignored -> sb.append("[]");
                    case PathSegment.MatchElement me -> {
                        sb.append('[');
                        me.filter().appendSnbt(sb);
                        sb.append(']');
                    }
                }
            }
            return sb.toString();
        }

        /** Converts this AST into `:mcf-ir`'s {@link CompiledPath}. */
        public CompiledPath toCompiledPath() {
            List<CompiledPath.PathSegment> out = new ArrayList<>(segments.size() + 2);
            for (PathSegment seg : segments) {
                switch (seg) {
                    case PathSegment.RootFilter rf -> out.add(new CompiledPath.PathSegment.FilteredCompound(rf.filter().entries()));
                    case PathSegment.FieldKey fk -> out.add(new CompiledPath.PathSegment.FieldKey(fk.key()));
                    case PathSegment.MatchObject mo -> {
                        out.add(new CompiledPath.PathSegment.FieldKey(mo.key()));
                        out.add(new CompiledPath.PathSegment.FilteredCompound(mo.filter().entries()));
                    }
                    case PathSegment.IndexedElement ie -> out.add(new CompiledPath.PathSegment.Index(ie.index()));
                    case PathSegment.AllElements ignored -> out.add(new CompiledPath.PathSegment.AllElements());
                    case PathSegment.MatchElement me -> out.add(new CompiledPath.PathSegment.FilteredList(me.filter().entries()));
                }
            }
            return new CompiledPath(out, format());
        }
    }

    /** Sealed AST of the 6 Vanilla {@code NbtPathArgument.Node} segment kinds. */
    public sealed interface PathSegment permits
            PathSegment.RootFilter,
            PathSegment.FieldKey,
            PathSegment.MatchObject,
            PathSegment.IndexedElement,
            PathSegment.AllElements,
            PathSegment.MatchElement {

        /** Leading root compound filter {@code {...}}. */
        record RootFilter(NbtValue.NbtCompound filter) implements PathSegment {
            public RootFilter { Objects.requireNonNull(filter, "filter"); }
        }

        /** Compound field lookup {@code key} or {@code "key"} / {@code 'key'}. */
        record FieldKey(String key, boolean quoted) implements PathSegment {
            public FieldKey { Objects.requireNonNull(key, "key"); }
        }

        /** Compound field with inline filter {@code key{...}}. */
        record MatchObject(String key, boolean quoted, NbtValue.NbtCompound filter) implements PathSegment {
            public MatchObject {
                Objects.requireNonNull(key, "key");
                Objects.requireNonNull(filter, "filter");
            }
        }

        /** List/array element by signed index {@code [0]}, {@code [-1]}. */
        record IndexedElement(int index) implements PathSegment {}

        /** All elements wildcard {@code []}. */
        record AllElements() implements PathSegment {}

        /** List element matching compound filter {@code [{...}]}. */
        record MatchElement(NbtValue.NbtCompound filter) implements PathSegment {
            public MatchElement { Objects.requireNonNull(filter, "filter"); }
        }
    }

    /** Handles to all installed NBT path rules in a {@link Dictionary}. */
    public record NbtPathRules<S extends TrackedInput>(
            NamedRule<S, ParsedNbtPath> pathRule,
            NamedRule<S, PathSegment> firstSegmentRule,
            NamedRule<S, PathSegment> segmentRule,
            NamedRule<S, PathSegment> fieldSegmentRule,
            NamedRule<S, PathSegment> bracketSegmentRule,
            NamedRule<S, ParsedKey> keyRule,
            NamedRule<S, String> unquotedKeyRule,
            NamedRule<S, Integer> indexRule
    ) {
    }

    /**
     * Installs (idempotently) all NBT path rules into {@code dict}, reusing
     * {@link SnbtPackratGrammar#install(Dictionary)} for {@code {filter}} compounds.
     */
    public static <S extends TrackedInput> NbtPathRules<S> install(Dictionary<S> dict) {
        return install(dict, SnbtHostOps.STANDALONE_COMPAT);
    }

    /**
     * Installs (idempotently) all NBT path rules into {@code dict}, ensuring embedded SNBT
     * {@code {filter}} compounds use the specified {@link SnbtPackratGrammar.Dialect}.
     */
    public static <S extends TrackedInput> NbtPathRules<S> install(
            Dictionary<S> dict,
            SnbtPackratGrammar.Dialect snbtDialect
    ) {
        return install(dict, SnbtPackratGrammar.hostOpsForDialect(Objects.requireNonNull(snbtDialect, "snbtDialect")));
    }

    /**
     * Installs (idempotently) all NBT path rules into {@code dict}, ensuring embedded SNBT
     * {@code {filter}} compounds use the specified {@link SnbtHostOps}.
     */
    public static <S extends TrackedInput> NbtPathRules<S> install(
            Dictionary<S> dict,
            SnbtHostOps hostOps
    ) {
        Objects.requireNonNull(dict, "dict");
        Objects.requireNonNull(hostOps, "hostOps");
        if (GrammarSupport.isBound(dict, NBT_PATH)) {
            return new NbtPathRules<>(
                    dict.getOrThrow(NBT_PATH),
                    dict.getOrThrow(NBT_PATH_FIRST_SEGMENT),
                    dict.getOrThrow(NBT_PATH_SEGMENT),
                    dict.getOrThrow(NBT_PATH_FIELD_SEG),
                    dict.getOrThrow(NBT_PATH_BRACKET),
                    dict.getOrThrow(NBT_PATH_KEY),
                    dict.getOrThrow(NBT_PATH_UNQUOTED_KEY),
                    dict.getOrThrow(NBT_PATH_INDEX)
            );
        }

        SnbtPackratGrammar.SnbtRules<S> snbt = SnbtPackratGrammar.install(dict, hostOps);

        NamedRule<S, String> quotedKeyRule = dict.put(NBT_PATH_QUOTED_KEY, nbtPathQuotedStringRule());
        NamedRule<S, String> unquotedKeyRule = dict.put(
                NBT_PATH_UNQUOTED_KEY,
                StringTerms.charsWhile(NbtPathPackratGrammar::isUnquotedKeyCharInt, 1)
        );

        NamedRule<S, ParsedKey> keyRule = dict.put(
                NBT_PATH_KEY,
                Term.alternative(
                        Term.named(quotedKeyRule, KEY_QUOTED),
                        Term.named(unquotedKeyRule, KEY_UNQUOTED)
                ),
                scope -> {
                    String q = scope.get(KEY_QUOTED);
                    if (q != null) return q.isEmpty() ? null : new ParsedKey(q, true);
                    String u = scope.get(KEY_UNQUOTED);
                    return (u != null && !u.isEmpty()) ? new ParsedKey(u, false) : null;
                }
        );

        NamedRule<S, Integer> indexRule = dict.put(
                NBT_PATH_INDEX,
                Rule.startingWith(INT_FIRST, false, state -> readSignedInt(state.input()))
        );

        NamedRule<S, Boolean> allElemsCloseRule = dict.put(
                NBT_PATH_ALL_ELEMENTS,
                Rule.startingWith(CLOSE_BRACKET_FIRST, false, state -> {
                    S input = state.input();
                    if (input.canRead() && input.peek() == ']') {
                        input.skip();
                        return Boolean.TRUE;
                    }
                    return null;
                })
        );

        NamedRule<S, PathSegment> bracketRule = dict.put(
                NBT_PATH_BRACKET,
                Term.sequence(
                        StringTerms.character('['),
                        Term.cut(),
                        Term.alternative(
                                Term.sequence(
                                        Term.named(snbt.compoundRule(), FILTER_COMPOUND),
                                        StringTerms.character(']')
                                ),
                                Term.named(allElemsCloseRule, NBT_PATH_ALL_ELEMENTS),
                                Term.sequence(
                                        Term.named(indexRule, NBT_PATH_INDEX),
                                        StringTerms.character(']')
                                )
                        )
                ),
                scope -> {
                    NbtValue.NbtCompound filter = scope.get(FILTER_COMPOUND);
                    if (filter != null) return new PathSegment.MatchElement(filter);
                    if (Boolean.TRUE.equals(scope.get(NBT_PATH_ALL_ELEMENTS))) return new PathSegment.AllElements();
                    Integer idx = scope.get(NBT_PATH_INDEX);
                    return idx != null ? new PathSegment.IndexedElement(idx) : null;
                }
        );

        NamedRule<S, PathSegment> fieldSegRule = dict.put(
                NBT_PATH_FIELD_SEG,
                Term.sequence(
                        Term.named(keyRule, NBT_PATH_KEY),
                        Term.optional(Term.named(snbt.compoundRule(), FILTER_COMPOUND))
                ),
                scope -> {
                    ParsedKey pk = scope.get(NBT_PATH_KEY);
                    if (pk == null) return null;
                    NbtValue.NbtCompound filter = scope.get(FILTER_COMPOUND);
                    return filter != null
                            ? new PathSegment.MatchObject(pk.key(), pk.quoted(), filter)
                            : new PathSegment.FieldKey(pk.key(), pk.quoted());
                }
        );

        NamedRule<S, PathSegment> firstSegmentRule = dict.put(
                NBT_PATH_FIRST_SEGMENT,
                Term.alternative(
                        Term.named(snbt.compoundRule(), ROOT_FILTER_COMPOUND),
                        Term.named(bracketRule, NBT_PATH_BRACKET),
                        Term.named(fieldSegRule, NBT_PATH_FIELD_SEG)
                ),
                scope -> {
                    NbtValue.NbtCompound root = scope.get(ROOT_FILTER_COMPOUND);
                    if (root != null) return new PathSegment.RootFilter(root);
                    PathSegment br = scope.get(NBT_PATH_BRACKET);
                    if (br != null) return br;
                    return scope.get(NBT_PATH_FIELD_SEG);
                }
        );

        NamedRule<S, PathSegment> segmentRule = dict.put(
                NBT_PATH_SEGMENT,
                Term.alternative(
                        Term.named(bracketRule, NBT_PATH_BRACKET),
                        Term.sequence(
                                StringTerms.character('.'),
                                Term.alternative(
                                        Term.named(bracketRule, NBT_PATH_BRACKET),
                                        Term.named(fieldSegRule, NBT_PATH_FIELD_SEG)
                                )
                        )
                ),
                scope -> {
                    PathSegment br = scope.get(NBT_PATH_BRACKET);
                    return br != null ? br : scope.get(NBT_PATH_FIELD_SEG);
                }
        );

        NamedRule<S, Boolean> trailingDotRule = dict.put(
                NBT_PATH_TRAILING_DOT,
                Rule.startingWith(DOT_FIRST, false, state -> {
                    S input = state.input();
                    if (input.canRead() && input.peek() == '.') {
                        if (input.canRead(2) && input.peek(1) != ' ') {
                            return null;
                        }
                        input.skip();
                        return Boolean.TRUE;
                    }
                    return null;
                })
        );

        NamedRule<S, ParsedNbtPath> pathRule = dict.put(
                NBT_PATH,
                Term.sequence(
                        Term.named(firstSegmentRule, NBT_PATH_FIRST_SEGMENT),
                        Term.repeated(segmentRule, TAIL_SEGMENTS, 0),
                        Term.optional(Term.ignore(trailingDotRule))
                ),
                scope -> {
                    PathSegment first = scope.get(NBT_PATH_FIRST_SEGMENT);
                    if (first == null) return null;
                    List<PathSegment> tail = scope.getOrThrow(TAIL_SEGMENTS);
                    if (tail.isEmpty()) {
                        return new ParsedNbtPath(List.of(first));
                    }
                    List<PathSegment> all = new ArrayList<>(tail.size() + 1);
                    all.add(first);
                    all.addAll(tail);
                    return new ParsedNbtPath(all);
                }
        );

        return new NbtPathRules<>(
                pathRule,
                firstSegmentRule,
                segmentRule,
                fieldSegRule,
                bracketRule,
                keyRule,
                unquotedKeyRule,
                indexRule
        );
    }

    /** Creates a standalone full-input grammar for an NBT path (rejects trailing garbage or trailing {@code .}). */
    public static <S extends TrackedInput> Grammar<S, ParsedNbtPath> createGrammar() {
        return createGrammar(SnbtHostOps.STANDALONE_COMPAT);
    }

    /** Creates a standalone full-input grammar for an NBT path backed by {@code hostOps} for {@code {filter}} compounds. */
    public static <S extends TrackedInput> Grammar<S, ParsedNbtPath> createGrammar(SnbtHostOps hostOps) {
        Dictionary<S> dict = new Dictionary<>();
        NbtPathRules<S> rules = install(dict, hostOps);
        NamedRule<S, ParsedNbtPath> top = dict.put(
                TOP_NBT_PATH,
                Term.sequence(
                        Term.named(rules.pathRule(), TOP_NBT_PATH),
                        StringTerms.eof()
                ),
                scope -> scope.getOrThrow(TOP_NBT_PATH)
        );
        return new Grammar<>(dict, top);
    }

    /** Formats a compound field key for Vanilla {@code NbtPathArgument} syntax. */
    public static void appendFormattedKey(StringBuilder sb, String key, boolean forceQuoted) {
        if (!forceQuoted && !key.isEmpty()) {
            boolean allUnquoted = true;
            for (int i = 0; i < key.length(); i++) {
                if (!isUnquotedKeyChar(key.charAt(i))) {
                    allUnquoted = false;
                    break;
                }
            }
            if (allUnquoted) {
                sb.append(key);
                return;
            }
        }
        sb.append('"');
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            if (c == '\\' || c == '"') {
                sb.append('\\');
            }
            sb.append(c);
        }
        sb.append('"');
    }

    /**
     * Brigadier-strict quoted key rule matching Vanilla {@code NbtPathArgument} ({@code StringReader.readStringUntil}):
     * accepts ONLY {@code \\} and {@code \} followed by the opening quote character ({@code \"} or {@code \'}).
     */
    private static <S extends TrackedInput> Rule<S, String> nbtPathQuotedStringRule() {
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
                    if (esc == '\\' || esc == quote) {
                        sb.append(esc);
                    } else {
                        input.setCursor(start);
                        return null;
                    }
                } else if (c == quote) {
                    if (sb.isEmpty()) {
                        input.setCursor(start);
                        return null;
                    }
                    return sb.toString();
                } else {
                    sb.append(c);
                }
            }
            input.setCursor(start);
            return null;
        });
    }

    /** Vanilla NBT path unquoted field identifier character class matching {@code NbtPathArgument.isAllowedInUnquotedName}. */
    public static boolean isUnquotedKeyChar(char c) {
        return c != ' '
                && c != '"'
                && c != '\''
                && c != '.'
                && c != '['
                && c != ']'
                && c != '{'
                && c != '}';
    }

    private static boolean isUnquotedKeyCharInt(int c) {
        return c >= 0 && c <= Character.MAX_VALUE && isUnquotedKeyChar((char) c);
    }

    private static Integer readSignedInt(TrackedInput input) {
        int start = input.cursor();
        if (input.canRead() && input.peek() == '-') {
            input.skip();
        }
        int digitsStart = input.cursor();
        while (input.canRead()) {
            char c = input.peek();
            if (c >= '0' && c <= '9') {
                input.skip();
            } else {
                break;
            }
        }
        if (input.cursor() == digitsStart) {
            input.setCursor(start);
            return null;
        }
        try {
            return Integer.parseInt(input.substring(start, input.cursor()));
        } catch (NumberFormatException e) {
            input.setCursor(start);
            return null;
        }
    }
}
