package com.mcfjit.frontend.packrat.grammar;

import com.mcfjit.frontend.packrat.core.Atom;
import com.mcfjit.frontend.packrat.core.Dictionary;
import com.mcfjit.frontend.packrat.core.Grammar;
import com.mcfjit.frontend.packrat.core.NamedRule;
import com.mcfjit.frontend.packrat.core.StringTerms;
import com.mcfjit.frontend.packrat.core.Term;
import com.mcfjit.frontend.packrat.core.TrackedInput;
import com.mcfjit.ir.model.CompiledPath;
import com.mcfjit.ir.model.NbtValue;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Pure-functional, fine-grained Packrat grammar for Minecraft NBT paths producing
 * {@link CompiledPath}.
 * <p>
 * Decomposes paths into independently memoized {@link NamedRule} segments:
 * <ul>
 *   <li>{@code rootCompoundFilter}: {@code {...}} (reusing {@link SnbtPackratGrammar#SNBT_COMPOUND})</li>
 *   <li>{@code fieldSegment}: quoted or unquoted key with optional {@code {...}} compound filter</li>
 *   <li>{@code indexSegment}: {@code [int]}, {@code []}, or {@code [{...}]} (reusing {@link SnbtPackratGrammar#SNBT_COMPOUND})</li>
 * </ul>
 * Rejects pure signed integers at root (e.g. {@code 0}, {@code -5}, {@code 42}) so optional paths
 * before integer bounds in {@code data modify ... string} disambiguate cleanly.
 */
public final class NbtPathPackratGrammar {

    public static final Atom<CompiledPath> NBT_PATH = Atom.of("nbt_path:path");
    public static final Atom<CompiledPath.PathSegment.FilteredCompound> ROOT_COMPOUND_FILTER = Atom.of("nbt_path:root_compound_filter");
    public static final Atom<List<CompiledPath.PathSegment>> FIELD_SEGMENT = Atom.of("nbt_path:field_segment");
    public static final Atom<CompiledPath.PathSegment> INDEX_SEGMENT = Atom.of("nbt_path:index_segment");
    public static final Atom<String> FIELD_KEY = Atom.of("nbt_path:field_key");
    public static final Atom<List<CompiledPath.PathSegment>> TAIL_SEGMENT = Atom.of("nbt_path:tail_segment");

    private static final Atom<String> UNQUOTED_FIELD_KEY = Atom.of("nbt_path:unquoted_field_key");
    private static final Atom<Integer> INDEX_INT = Atom.of("nbt_path:index_int");
    private static final Atom<Boolean> INDEX_ALL = Atom.of("nbt_path:index_all");
    private static final Atom<List<CompiledPath.PathSegment>> HEAD_SEGMENTS = Atom.of("nbt_path:head_segments");
    private static final Atom<List<List<CompiledPath.PathSegment>>> TAIL_LIST = Atom.of("nbt_path:tail_list");
    private static final Atom<CompiledPath> TOP_NBT_PATH = Atom.of("nbt_path:top");

    private NbtPathPackratGrammar() {
    }

    /** Handles to the installed NBT path rules in a {@link Dictionary}. */
    public record NbtPathRules<S extends TrackedInput>(
            NamedRule<S, CompiledPath> pathRule,
            NamedRule<S, CompiledPath.PathSegment.FilteredCompound> rootCompoundFilterRule,
            NamedRule<S, List<CompiledPath.PathSegment>> fieldSegmentRule,
            NamedRule<S, CompiledPath.PathSegment> indexSegmentRule,
            NamedRule<S, String> fieldKeyRule,
            NamedRule<S, List<CompiledPath.PathSegment>> tailSegmentRule
    ) {
    }

    /** Installs (idempotently) NBT path rules and required SNBT rules into {@code dict}. */
    public static <S extends TrackedInput> NbtPathRules<S> install(Dictionary<S> dict) {
        Objects.requireNonNull(dict, "dict");
        return install(dict, SnbtPackratGrammar.install(dict));
    }

    /** Installs (idempotently) NBT path rules into {@code dict}, reusing {@code snbt}. */
    public static <S extends TrackedInput> NbtPathRules<S> install(
            Dictionary<S> dict,
            SnbtPackratGrammar.SnbtRules<S> snbt
    ) {
        Objects.requireNonNull(dict, "dict");
        Objects.requireNonNull(snbt, "snbt");
        if (GrammarSupport.isBound(dict, NBT_PATH)) {
            return new NbtPathRules<>(
                    dict.getOrThrow(NBT_PATH),
                    dict.getOrThrow(ROOT_COMPOUND_FILTER),
                    dict.getOrThrow(FIELD_SEGMENT),
                    dict.getOrThrow(INDEX_SEGMENT),
                    dict.getOrThrow(FIELD_KEY),
                    dict.getOrThrow(TAIL_SEGMENT)
            );
        }

        Term<S> ws = StringTerms.whitespace();

        NamedRule<S, CompiledPath.PathSegment.FilteredCompound> rootCompoundFilterRule = dict.put(
                ROOT_COMPOUND_FILTER,
                Term.named(snbt.compoundRule(), SnbtPackratGrammar.SNBT_COMPOUND),
                scope -> new CompiledPath.PathSegment.FilteredCompound(
                        scope.getOrThrow(SnbtPackratGrammar.SNBT_COMPOUND).entries()
                )
        );

        NamedRule<S, String> unquotedFieldKeyRule = dict.put(
                UNQUOTED_FIELD_KEY,
                StringTerms.charsWhile(NbtPathPackratGrammar::isAllowedInUnquotedPathKey, 1)
        );

        NamedRule<S, String> fieldKeyRule = dict.put(
                FIELD_KEY,
                Term.alternative(
                        Term.named(snbt.quotedStringRule(), FIELD_KEY),
                        Term.named(unquotedFieldKeyRule, FIELD_KEY)
                ),
                scope -> scope.getOrThrow(FIELD_KEY)
        );

        NamedRule<S, List<CompiledPath.PathSegment>> fieldSegmentRule = dict.put(
                FIELD_SEGMENT,
                Term.sequence(
                        Term.named(fieldKeyRule),
                        Term.optional(Term.sequence(
                                Term.positiveLookahead(StringTerms.character('{')),
                                Term.cut(),
                                Term.named(snbt.compoundRule(), SnbtPackratGrammar.SNBT_COMPOUND)
                        ))
                ),
                scope -> {
                    String key = scope.getOrThrow(FIELD_KEY);
                    NbtValue.NbtCompound filter = scope.get(SnbtPackratGrammar.SNBT_COMPOUND);
                    if (filter != null) {
                        return List.of(
                                new CompiledPath.PathSegment.FieldKey(key),
                                new CompiledPath.PathSegment.FilteredCompound(filter.entries())
                        );
                    }
                    return List.of(new CompiledPath.PathSegment.FieldKey(key));
                }
        );

        NamedRule<S, CompiledPath.PathSegment> indexSegmentRule = dict.put(
                INDEX_SEGMENT,
                Term.sequence(
                        StringTerms.character('['),
                        ws,
                        Term.alternative(
                                Term.sequence(
                                        StringTerms.character(']'),
                                        Term.marker(INDEX_ALL, Boolean.TRUE)
                                ),
                                Term.sequence(
                                        Term.named(snbt.compoundRule(), SnbtPackratGrammar.SNBT_COMPOUND),
                                        ws,
                                        StringTerms.character(']')
                                ),
                                Term.sequence(
                                        (state, scope, control) -> {
                                            Integer idx = StringTerms.<S>integer().parse(state);
                                            if (idx == null) {
                                                return false;
                                            }
                                            scope.put(INDEX_INT, idx);
                                            return true;
                                        },
                                        ws,
                                        StringTerms.character(']')
                                )
                        )
                ),
                scope -> {
                    if (Boolean.TRUE.equals(scope.get(INDEX_ALL))) {
                        return new CompiledPath.PathSegment.AllElements();
                    }
                    NbtValue.NbtCompound filter = scope.get(SnbtPackratGrammar.SNBT_COMPOUND);
                    if (filter != null) {
                        return new CompiledPath.PathSegment.FilteredList(filter.entries());
                    }
                    return new CompiledPath.PathSegment.Index(scope.getOrThrow(INDEX_INT));
                }
        );

        NamedRule<S, List<CompiledPath.PathSegment>> tailSegmentRule = dict.put(
                TAIL_SEGMENT,
                Term.alternative(
                        Term.named(indexSegmentRule),
                        Term.sequence(
                                StringTerms.character('.'),
                                Term.named(fieldSegmentRule)
                        )
                ),
                scope -> {
                    CompiledPath.PathSegment idx = scope.get(INDEX_SEGMENT);
                    if (idx != null) {
                        return List.of(idx);
                    }
                    return scope.getOrThrow(FIELD_SEGMENT);
                }
        );

        Term<S> pathBoundary = Term.negativeLookahead((state, scope, control) ->
                state.input().canRead() && !Character.isWhitespace(state.input().peek()));

        NamedRule<S, CompiledPath> pathRule = dict.put(
                NBT_PATH,
                GrammarSupport.withRawSlice(
                        Term.sequence(
                                Term.alternative(
                                        Term.named(rootCompoundFilterRule),
                                        Term.named(indexSegmentRule),
                                        Term.named(fieldSegmentRule, HEAD_SEGMENTS)
                                ),
                                Term.repeated(tailSegmentRule, TAIL_LIST, 0),
                                pathBoundary
                        ),
                        (scope, raw) -> {
                            List<List<CompiledPath.PathSegment>> tail = scope.getOrThrow(TAIL_LIST);
                            if (tail.isEmpty() && isPureSignedInteger(raw)) {
                                return null;
                            }
                            if (raw.equals("{}")) {
                                return CompiledPath.ROOT;
                            }
                            List<CompiledPath.PathSegment> segments = new ArrayList<>();
                            CompiledPath.PathSegment.FilteredCompound rootFilter = scope.get(ROOT_COMPOUND_FILTER);
                            if (rootFilter != null) {
                                segments.add(rootFilter);
                            } else {
                                CompiledPath.PathSegment rootIdx = scope.get(INDEX_SEGMENT);
                                if (rootIdx != null) {
                                    segments.add(rootIdx);
                                } else {
                                    segments.addAll(scope.getOrThrow(HEAD_SEGMENTS));
                                }
                            }
                            for (List<CompiledPath.PathSegment> chunk : tail) {
                                segments.addAll(chunk);
                            }
                            return new CompiledPath(segments, raw);
                        }
                )
        );

        return new NbtPathRules<>(
                pathRule,
                rootCompoundFilterRule,
                fieldSegmentRule,
                indexSegmentRule,
                fieldKeyRule,
                tailSegmentRule
        );
    }

    /** Creates a standalone full-input grammar for {@link CompiledPath}. */
    public static <S extends TrackedInput> Grammar<S, CompiledPath> createGrammar() {
        Dictionary<S> dict = new Dictionary<>();
        NbtPathRules<S> rules = install(dict);
        NamedRule<S, CompiledPath> top = dict.put(
                TOP_NBT_PATH,
                Term.sequence(Term.named(rules.pathRule(), TOP_NBT_PATH), StringTerms.eof()),
                scope -> scope.getOrThrow(TOP_NBT_PATH)
        );
        return new Grammar<>(dict, top);
    }

    private static boolean isAllowedInUnquotedPathKey(int c) {
        return !Character.isWhitespace(c)
                && c != '"'
                && c != '\''
                && c != '['
                && c != ']'
                && c != '.'
                && c != '{'
                && c != '}';
    }

    private static boolean isPureSignedInteger(String raw) {
        int len = raw.length();
        if (len == 0) {
            return false;
        }
        int i = 0;
        char c0 = raw.charAt(0);
        if (c0 == '-' || c0 == '+') {
            if (len == 1) {
                return c0 == '-';
            }
            i = 1;
        }
        for (; i < len; i++) {
            char c = raw.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }
}
