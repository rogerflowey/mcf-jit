package com.mcfjit.ir.model;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * Pre-parsed NBT path for zero-allocation / zero-re-parsing runtime storage &amp; entity access.
 * Supports both static paths and parametric macro path segments ({@link PathSegment.DynamicFieldKey}
 * and {@link PathSegment.DynamicIndex}) with strict Vanilla NBT path injection guards.
 */
public record CompiledPath(List<PathSegment> segments, String rawPath) {

    public static final CompiledPath ROOT = new CompiledPath(List.of(), "");

    public CompiledPath {
        segments = List.copyOf(Objects.requireNonNull(segments, "segments"));
        Objects.requireNonNull(rawPath, "rawPath");
    }

    public sealed interface PathSegment permits
            PathSegment.FieldKey,
            PathSegment.Index,
            PathSegment.DynamicFieldKey,
            PathSegment.DynamicIndex,
            PathSegment.AllElements,
            PathSegment.FilteredCompound,
            PathSegment.FilteredList {

        record FieldKey(String key) implements PathSegment {}
        record Index(int index) implements PathSegment {}

        /**
         * Macro-parameterized compound field key such as {@code $(id)}, {@code prefix_$(k)_suffix},
         * or quoted {@code "$(id)"}.
         * <p>
         * Invariant: {@code literals.size() == varNames.size() + 1} and {@code !varNames.isEmpty()}.
         */
        record DynamicFieldKey(List<String> literals, List<String> varNames, boolean quoted) implements PathSegment {
            public DynamicFieldKey {
                literals = List.copyOf(Objects.requireNonNull(literals, "literals"));
                varNames = List.copyOf(Objects.requireNonNull(varNames, "varNames"));
                if (varNames.isEmpty()) {
                    throw new IllegalArgumentException("DynamicFieldKey must have at least one variable");
                }
                if (literals.size() != varNames.size() + 1) {
                    throw new IllegalArgumentException("literals.size() must equal varNames.size() + 1");
                }
            }

            /**
             * Resolves this dynamic field key from {@code macroArgs} with strict Vanilla NBT-path
             * injection guards. Returns {@code null} whenever any variable is missing or contains
             * characters that would alter NBT path structure in Vanilla macro textual expansion.
             */
            public String resolveStrict(
                    Object[] macroArgs,
                    List<String> paramNames,
                    Function<Object, String> stringifier
            ) {
                if (macroArgs == null || paramNames == null) return null;
                int n = varNames.size();
                if (n == 1 && literals.get(0).isEmpty() && literals.get(1).isEmpty()) {
                    int idx = paramNames.indexOf(varNames.get(0));
                    if (idx < 0 || idx >= macroArgs.length || macroArgs[idx] == null) return null;
                    String v = stringifier.apply(macroArgs[idx]);
                    if (v == null || !isSafeDynamicKeyValue(v, quoted)) return null;
                    return (!quoted && v.isEmpty()) ? null : v;
                }
                StringBuilder sb = new StringBuilder(32);
                for (int i = 0; i < n; i++) {
                    sb.append(literals.get(i));
                    int idx = paramNames.indexOf(varNames.get(i));
                    if (idx < 0 || idx >= macroArgs.length || macroArgs[idx] == null) return null;
                    String v = stringifier.apply(macroArgs[idx]);
                    if (v == null || !isSafeDynamicKeyValue(v, quoted)) return null;
                    sb.append(v);
                }
                sb.append(literals.get(n));
                String res = sb.toString();
                return (!quoted && res.isEmpty()) ? null : res;
            }
        }

        /**
         * Macro-parameterized list/array index {@code list[$(i)]}.
         */
        record DynamicIndex(String varName) implements PathSegment {
            public DynamicIndex {
                Objects.requireNonNull(varName, "varName");
            }

            /**
             * Resolves a strict signed 32-bit integer index from {@code macroArgs}.
             * Returns {@code null} if missing or if a string contains whitespace, trailing characters,
             * path delimiters (e.g. {@code "0].x"}), or non-integer text.
             */
            public Integer resolveStrict(
                    Object[] macroArgs,
                    List<String> paramNames,
                    Function<Object, String> stringifier
            ) {
                if (macroArgs == null || paramNames == null) return null;
                int idx = paramNames.indexOf(varName);
                if (idx < 0 || idx >= macroArgs.length || macroArgs[idx] == null) return null;
                Object raw = macroArgs[idx];
                if (raw instanceof Byte || raw instanceof Short || raw instanceof Integer) {
                    return ((Number) raw).intValue();
                }
                if (raw instanceof Long l) {
                    long lv = l;
                    return (lv >= Integer.MIN_VALUE && lv <= Integer.MAX_VALUE) ? Integer.valueOf((int) lv) : null;
                }
                String s = stringifier.apply(raw);
                if (s == null || !isCleanSignedInt(s)) return null;
                try {
                    long lv = Long.parseLong(s);
                    return (lv >= Integer.MIN_VALUE && lv <= Integer.MAX_VALUE) ? Integer.valueOf((int) lv) : null;
                } catch (NumberFormatException ignored) {
                    return null;
                }
            }
        }

        record AllElements() implements PathSegment {}
        record FilteredCompound(Map<String, NbtValue> filter) implements PathSegment {
            public FilteredCompound { filter = Map.copyOf(filter); }
        }
        record FilteredList(Map<String, NbtValue> filter) implements PathSegment {
            public FilteredList { filter = Map.copyOf(filter); }
        }
    }

    /**
     * Top-level key for {@code StorageEffect} tracking keyed by {@code (namespace, topKey)}.
     * Returns {@code "*"} whenever segment 0 is empty, dynamic, or non-field.
     */
    public String topKey() {
        if (segments.isEmpty()) return "*";
        if (segments.get(0) instanceof PathSegment.FieldKey fk) {
            return fk.key();
        }
        return "*";
    }

    public boolean isEmpty() {
        return segments.isEmpty();
    }

    /** Returns {@code true} iff any segment is {@link PathSegment.DynamicFieldKey} or {@link PathSegment.DynamicIndex}. */
    public boolean hasDynamicSegments() {
        for (int i = 0; i < segments.size(); i++) {
            PathSegment seg = segments.get(i);
            if (seg instanceof PathSegment.DynamicFieldKey || seg instanceof PathSegment.DynamicIndex) {
                return true;
            }
        }
        return false;
    }

    /** Ordered distinct macro variable names referenced by dynamic segments of this path. */
    public List<String> referencedMacroVars() {
        if (!hasDynamicSegments()) return List.of();
        Set<String> vars = new LinkedHashSet<>();
        for (PathSegment seg : segments) {
            if (seg instanceof PathSegment.DynamicFieldKey dfk) {
                vars.addAll(dfk.varNames());
            } else if (seg instanceof PathSegment.DynamicIndex di) {
                vars.add(di.varName());
            }
        }
        return List.copyOf(vars);
    }

    /**
     * Validates whether {@code val} is safe to substitute into a single compound field key segment
     * without changing Vanilla NBT path structure:
     * <ul>
     *   <li>Unquoted: rejects whitespace/control chars and all Vanilla NBT path meta-characters
     *       ({@code . [ ] { } " '}).</li>
     *   <li>Quoted: rejects quotes ({@code " '}), backslash escape ({@code \}), and line/NUL control chars.</li>
     * </ul>
     */
    public static boolean isSafeDynamicKeyValue(String val, boolean quoted) {
        if (val == null) return false;
        for (int i = 0; i < val.length(); i++) {
            char c = val.charAt(i);
            if (quoted) {
                if (c == '"' || c == '\'' || c == '\\' || c == '\n' || c == '\r' || c == '\0') {
                    return false;
                }
            } else {
                if (c <= ' ' || c == '.' || c == '[' || c == ']' || c == '{' || c == '}' || c == '"' || c == '\'') {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean isCleanSignedInt(String s) {
        int len = s.length();
        if (len == 0) return false;
        int i = 0;
        if (s.charAt(0) == '-') {
            if (len == 1) return false;
            i = 1;
        }
        for (; i < len; i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    /**
     * Resolves all dynamic segments against {@code macroArgs} into a concrete static {@link CompiledPath}.
     * Returns {@code this} immediately if {@link #hasDynamicSegments()} is {@code false}.
     * If any dynamic segment fails its strict single-segment guard (e.g. a variable intentionally
     * expands to a multi-segment path {@code "a.b"} or {@code "arr[0]"}), falls back to parsing the
     * expanded raw path string; returns {@code null} on missing variables, whitespace/control chars,
     * or invalid path syntax.
     */
    public CompiledPath resolveToStatic(
            Object[] macroArgs,
            List<String> paramNames,
            Function<Object, String> stringifier
    ) {
        if (!hasDynamicSegments()) return this;
        List<PathSegment> resolved = new ArrayList<>(segments.size());
        boolean fallbackNeeded = false;
        for (int i = 0; i < segments.size(); i++) {
            PathSegment seg = segments.get(i);
            if (seg instanceof PathSegment.DynamicFieldKey dfk) {
                String k = dfk.resolveStrict(macroArgs, paramNames, stringifier);
                if (k == null) {
                    fallbackNeeded = true;
                    break;
                }
                resolved.add(new PathSegment.FieldKey(k));
            } else if (seg instanceof PathSegment.DynamicIndex di) {
                Integer idx = di.resolveStrict(macroArgs, paramNames, stringifier);
                if (idx == null) {
                    fallbackNeeded = true;
                    break;
                }
                resolved.add(new PathSegment.Index(idx));
            } else {
                resolved.add(seg);
            }
        }
        if (!fallbackNeeded) {
            return new CompiledPath(resolved, rawPath);
        }
        String expanded = expandRawPathForFallback(macroArgs, paramNames, stringifier);
        if (expanded == null || expanded.isEmpty()) return null;
        // Reject unquoted whitespace/control chars (textual token injection cannot be parsed as a pure path)
        boolean inQuote = false;
        char q = 0;
        for (int i = 0; i < expanded.length(); i++) {
            char c = expanded.charAt(i);
            if (inQuote) {
                if (c == '\\' && i + 1 < expanded.length()) { i++; continue; }
                if (c == q) inQuote = false;
            } else {
                if (c == '"' || c == '\'') { inQuote = true; q = c; }
                else if (c <= ' ') return null;
            }
        }
        try {
            return CompiledPath.parse(expanded);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /**
     * Expands {@link #rawPath()} using Vanilla {@code StringTemplate} semantics when a dynamic
     * segment fails its strict fast-path guard (e.g. a variable intentionally contains {@code "a.b"}
     * or {@code "items[0]"}). Returns {@code null} if any variable is missing or contains whitespace/newlines.
     */
    public String expandRawPathForFallback(
            Object[] macroArgs,
            List<String> paramNames,
            Function<Object, String> stringifier
    ) {
        if (macroArgs == null || paramNames == null) return null;
        String s = rawPath;
        int len = s.length();
        StringBuilder sb = new StringBuilder(len + 16);
        int i = 0;
        while (i < len) {
            char c = s.charAt(i);
            if (c == '$' && i + 1 < len && s.charAt(i + 1) == '(') {
                int close = s.indexOf(')', i + 2);
                if (close < 0) return null;
                String vname = s.substring(i + 2, close);
                int idx = paramNames.indexOf(vname);
                if (idx < 0 || idx >= macroArgs.length || macroArgs[idx] == null) return null;
                String val = stringifier.apply(macroArgs[idx]);
                if (val == null) return null;
                for (int k = 0; k < val.length(); k++) {
                    char vc = val.charAt(k);
                    if (vc == '\n' || vc == '\r' || vc == '\0') return null;
                }
                sb.append(val);
                i = close + 1;
            } else {
                sb.append(c);
                i++;
            }
        }
        return sb.toString();
    }

    /**
     * Parses a macro NBT path template containing {@code $(var)} placeholders (e.g.
     * {@code items.$(id).count}, {@code "$(k)".val}, or {@code list[$(i)]}) into a parametric
     * {@link CompiledPath}. Returns {@code null} on unsupported/malformed templates (e.g. macro
     * variables inside SNBT filters {@code {a:$(x)}}, partial index expressions {@code [$(i)0]},
     * or unterminated delimiters) so the caller fails closed cleanly.
     */
    public static CompiledPath tryParseTemplate(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String s = raw.trim();
        if (!s.contains("$(")) {
            try {
                return parse(s);
            } catch (RuntimeException ex) {
                return null;
            }
        }
        List<PathSegment> segs = new ArrayList<>();
        int i = 0;
        int n = s.length();
        while (i < n) {
            char c = s.charAt(i);
            if (c == '.') {
                if (i == 0 || i + 1 >= n || s.charAt(i + 1) == '.') return null;
                i++;
                continue;
            }
            if (c == '[') {
                int close;
                try {
                    close = findMatching(s, i, '[', ']');
                } catch (IllegalArgumentException ex) {
                    return null;
                }
                String inner = s.substring(i + 1, close).trim();
                if (inner.isEmpty()) {
                    segs.add(new PathSegment.AllElements());
                } else if (inner.startsWith("{")) {
                    if (inner.contains("$(")) return null;
                    try {
                        NbtValue.NbtCompound cmp = (NbtValue.NbtCompound) NbtValue.parseSnbt(inner);
                        segs.add(new PathSegment.FilteredList(cmp.entries()));
                    } catch (RuntimeException ex) {
                        return null;
                    }
                } else if (inner.startsWith("$(") && inner.endsWith(")") && inner.indexOf("$(", 2) < 0) {
                    String varName = inner.substring(2, inner.length() - 1);
                    if (!ResourceIdTemplate.isValidMacroVarName(varName)) return null;
                    segs.add(new PathSegment.DynamicIndex(varName));
                } else if (!inner.contains("$(")) {
                    try {
                        segs.add(new PathSegment.Index(Integer.parseInt(inner)));
                    } catch (NumberFormatException ex) {
                        return null;
                    }
                } else {
                    return null;
                }
                i = close + 1;
            } else if (c == '{') {
                int close;
                try {
                    close = findMatching(s, i, '{', '}');
                } catch (IllegalArgumentException ex) {
                    return null;
                }
                String snbt = s.substring(i, close + 1);
                if (snbt.contains("$(")) return null;
                try {
                    NbtValue.NbtCompound cmp = (NbtValue.NbtCompound) NbtValue.parseSnbt(snbt);
                    segs.add(new PathSegment.FilteredCompound(cmp.entries()));
                } catch (RuntimeException ex) {
                    return null;
                }
                i = close + 1;
            } else if (c == '"' || c == '\'') {
                char q = c;
                i++;
                StringBuilder curLit = new StringBuilder();
                List<String> lits = null;
                List<String> vars = null;
                boolean closed = false;
                while (i < n) {
                    char ch = s.charAt(i);
                    if (ch == q) {
                        i++;
                        closed = true;
                        break;
                    }
                    if (ch == '\\' && i + 1 < n) {
                        i++;
                        curLit.append(s.charAt(i++));
                        continue;
                    }
                    if (ch == '$' && i + 1 < n && s.charAt(i + 1) == '(') {
                        int close = s.indexOf(')', i + 2);
                        if (close < 0) return null;
                        String varName = s.substring(i + 2, close);
                        if (!ResourceIdTemplate.isValidMacroVarName(varName)) return null;
                        if (lits == null) {
                            lits = new ArrayList<>(2);
                            vars = new ArrayList<>(2);
                        }
                        lits.add(curLit.toString());
                        curLit.setLength(0);
                        vars.add(varName);
                        i = close + 1;
                        continue;
                    }
                    curLit.append(ch);
                    i++;
                }
                if (!closed) return null;
                if (i < n && s.charAt(i) != '.' && s.charAt(i) != '[' && s.charAt(i) != '{') {
                    return null;
                }
                if (vars != null) {
                    lits.add(curLit.toString());
                    segs.add(new PathSegment.DynamicFieldKey(lits, vars, true));
                } else {
                    segs.add(new PathSegment.FieldKey(curLit.toString()));
                }
            } else {
                StringBuilder curLit = new StringBuilder();
                List<String> lits = null;
                List<String> vars = null;
                int start = i;
                while (i < n) {
                    char ch = s.charAt(i);
                    if (ch == '.' || ch == '[' || ch == '{') break;
                    if (ch <= ' ' || ch == ']' || ch == '}' || ch == '"' || ch == '\'') return null;
                    if (ch == '$' && i + 1 < n && s.charAt(i + 1) == '(') {
                        int close = s.indexOf(')', i + 2);
                        if (close < 0) return null;
                        String varName = s.substring(i + 2, close);
                        if (!ResourceIdTemplate.isValidMacroVarName(varName)) return null;
                        if (lits == null) {
                            lits = new ArrayList<>(2);
                            vars = new ArrayList<>(2);
                        }
                        lits.add(curLit.toString());
                        curLit.setLength(0);
                        vars.add(varName);
                        i = close + 1;
                        continue;
                    }
                    curLit.append(ch);
                    i++;
                }
                if (i == start) return null;
                if (vars != null) {
                    lits.add(curLit.toString());
                    segs.add(new PathSegment.DynamicFieldKey(lits, vars, false));
                } else {
                    segs.add(new PathSegment.FieldKey(curLit.toString()));
                }
            }
        }
        return segs.isEmpty() ? null : new CompiledPath(segs, s);
    }

    public static CompiledPath parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return ROOT;
        }
        String s = raw.trim();
        if (s.equals("{}")) {
            return ROOT;
        }
        List<PathSegment> segs = new ArrayList<>();
        int i = 0;
        int n = s.length();
        while (i < n) {
            char c = s.charAt(i);
            if (c == '.') {
                i++;
                continue;
            }
            if (c == '[') {
                int close = findMatching(s, i, '[', ']');
                String inner = s.substring(i + 1, close).trim();
                if (inner.isEmpty()) {
                    segs.add(new PathSegment.AllElements());
                } else if (inner.startsWith("{")) {
                    NbtValue.NbtCompound cmp = (NbtValue.NbtCompound) NbtValue.parseSnbt(inner);
                    segs.add(new PathSegment.FilteredList(cmp.entries()));
                } else {
                    segs.add(new PathSegment.Index(Integer.parseInt(inner)));
                }
                i = close + 1;
            } else if (c == '{') {
                int close = findMatching(s, i, '{', '}');
                NbtValue.NbtCompound cmp = (NbtValue.NbtCompound) NbtValue.parseSnbt(s.substring(i, close + 1));
                segs.add(new PathSegment.FilteredCompound(cmp.entries()));
                i = close + 1;
            } else if (c == '"' || c == '\'') {
                char q = c;
                i++;
                StringBuilder sb = new StringBuilder();
                while (i < n && s.charAt(i) != q) {
                    if (s.charAt(i) == '\\' && i + 1 < n) i++;
                    sb.append(s.charAt(i++));
                }
                if (i < n) i++;
                segs.add(new PathSegment.FieldKey(sb.toString()));
            } else {
                int start = i;
                while (i < n && s.charAt(i) != '.' && s.charAt(i) != '[' && s.charAt(i) != '{') {
                    i++;
                }
                String key = s.substring(start, i);
                if (!key.isEmpty()) {
                    segs.add(new PathSegment.FieldKey(key));
                }
            }
        }
        return new CompiledPath(segs, s);
    }

    private static int findMatching(String s, int openIdx, char open, char close) {
        int depth = 0;
        boolean inQuote = false;
        char quoteChar = 0;
        for (int i = openIdx; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inQuote) {
                if (c == '\\') { i++; continue; }
                if (c == quoteChar) inQuote = false;
            } else {
                if (c == '"' || c == '\'') { inQuote = true; quoteChar = c; }
                else if (c == open) depth++;
                else if (c == close) {
                    depth--;
                    if (depth == 0) return i;
                }
            }
        }
        throw new IllegalArgumentException("Unclosed '" + open + "' in NBT path: " + s);
    }
}
