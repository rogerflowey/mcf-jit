package com.mcfjit.ir.model;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Pre-parsed NBT path for zero-allocation / zero-re-parsing runtime storage & entity access.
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
            PathSegment.AllElements,
            PathSegment.FilteredCompound,
            PathSegment.FilteredList {

        record FieldKey(String key) implements PathSegment {}
        record Index(int index) implements PathSegment {}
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
