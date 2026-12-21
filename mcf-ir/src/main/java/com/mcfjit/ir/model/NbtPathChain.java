package com.mcfjit.ir.model;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Pure MC-version-independent persistent NBT path segment chain used by Phase-2 Domain-2
 * SSA micro-ops ({@link OpRegistry#NBT_PATH_PUSH} &rarr; {@link OpRegistry#NBT_BUILD_PATH_DYN})
 * to splice cached static {@code NbtPathArgument.Node}s with dynamic SSA keys, indices, and
 * compound filters without string re-parsing or hidden {@code macroArgs[]} side channels.
 */
public final class NbtPathChain {

    public static final int SEG_FIELD_KEY = 0;
    public static final int SEG_INDEX = 1;
    public static final int SEG_ALL_ELEMENTS = 2;
    public static final int SEG_ROOT_FILTER = 3;
    public static final int SEG_MATCH_OBJECT = 4;
    public static final int SEG_MATCH_ELEMENT = 5;
    /** Pre-built static segment ({@link StaticSegment}, optionally pre-linked to a cached Mojang {@code Node}). */
    public static final int SEG_STATIC = 6;

    private NbtPathChain() {
    }

    /**
     * Immutable static NBT path segment descriptor placed in {@link ConstPool} so runtime adapters
     * can pre-build and cache the exact Mojang {@code NbtPathArgument.Node} ONCE at link time.
     */
    public record StaticSegment(
            int segKind,
            String key,
            int index,
            NbtValue.NbtCompound filter,
            boolean quoted
    ) {
        public StaticSegment {
            if (segKind < SEG_FIELD_KEY || segKind > SEG_MATCH_ELEMENT) {
                throw new IllegalArgumentException("Invalid StaticSegment kind: " + segKind);
            }
            if ((segKind == SEG_FIELD_KEY || segKind == SEG_MATCH_OBJECT) && key == null) {
                throw new IllegalArgumentException("Field/MatchObject segment requires non-null key");
            }
            if ((segKind == SEG_ROOT_FILTER || segKind == SEG_MATCH_OBJECT || segKind == SEG_MATCH_ELEMENT)
                    && filter == null) {
                throw new IllegalArgumentException("Filter segment requires non-null compound filter");
            }
        }

        public static StaticSegment fieldKey(String key, boolean quoted) {
            return new StaticSegment(SEG_FIELD_KEY, key, 0, null, quoted);
        }

        public static StaticSegment index(int index) {
            return new StaticSegment(SEG_INDEX, null, index, null, false);
        }

        public static StaticSegment allElements() {
            return new StaticSegment(SEG_ALL_ELEMENTS, null, 0, null, false);
        }

        public static StaticSegment rootFilter(NbtValue.NbtCompound filter) {
            return new StaticSegment(SEG_ROOT_FILTER, null, 0, filter, false);
        }

        public static StaticSegment matchObject(String key, boolean quoted, NbtValue.NbtCompound filter) {
            return new StaticSegment(SEG_MATCH_OBJECT, key, 0, filter, quoted);
        }

        public static StaticSegment matchElement(NbtValue.NbtCompound filter) {
            return new StaticSegment(SEG_MATCH_ELEMENT, null, 0, filter, false);
        }
    }

    /**
     * Persistent immutable chain node built by {@link OpRegistry#NBT_PATH_PUSH} so
     * {@code CfgGvnCsePass} can deduplicate shared dynamic path prefixes cleanly.
     */
    public record Node(Node prev, int segKind, Object primary, Object secondary) {
        public int depth() {
            int d = 0;
            for (Node cur = this; cur != null; cur = cur.prev) {
                d++;
            }
            return d;
        }

        /** Flattens this persistent chain into root-to-leaf segment order. */
        public List<Node> toOrderedList() {
            int len = depth();
            Node[] arr = new Node[len];
            int i = len - 1;
            for (Node cur = this; cur != null; cur = cur.prev) {
                arr[i--] = cur;
            }
            return List.of(arr);
        }
    }

    /**
     * Converts a chain of {@link Node}s (with IR {@link NbtValue.NbtCompound} filters) into a
     * concrete static {@link CompiledPath} (used by MC-free runtimes such as {@code MockRuntimeOps}).
     * Returns {@code null} if any required key, index, or compound filter is invalid.
     */
    public static CompiledPath toCompiledPath(Node tail) {
        if (tail == null) {
            return CompiledPath.ROOT;
        }
        List<Node> nodes = tail.toOrderedList();
        List<CompiledPath.PathSegment> segs = new ArrayList<>(nodes.size() + 2);
        StringBuilder raw = new StringBuilder();
        for (int i = 0; i < nodes.size(); i++) {
            Node n = nodes.get(i);
            int kind = n.segKind();
            Object primary = n.primary();
            Object secondary = n.secondary();
            boolean quoted = false;
            if (kind == SEG_STATIC) {
                if (!(primary instanceof StaticSegment ss)) {
                    return null;
                }
                kind = ss.segKind();
                quoted = ss.quoted();
                primary = switch (kind) {
                    case SEG_FIELD_KEY, SEG_MATCH_OBJECT -> ss.key();
                    case SEG_INDEX -> ss.index();
                    case SEG_ROOT_FILTER, SEG_MATCH_ELEMENT -> ss.filter();
                    default -> null;
                };
                secondary = (kind == SEG_MATCH_OBJECT) ? ss.filter() : null;
            }
            switch (kind) {
                case SEG_FIELD_KEY -> {
                    if (!(primary instanceof String key)) return null;
                    if (!segs.isEmpty()) raw.append('.');
                    raw.append(formatKey(key, quoted));
                    segs.add(new CompiledPath.PathSegment.FieldKey(key));
                }
                case SEG_INDEX -> {
                    if (!(primary instanceof Number num)) return null;
                    int idx = num.intValue();
                    raw.append('[').append(idx).append(']');
                    segs.add(new CompiledPath.PathSegment.Index(idx));
                }
                case SEG_ALL_ELEMENTS -> {
                    raw.append("[]");
                    segs.add(new CompiledPath.PathSegment.AllElements());
                }
                case SEG_ROOT_FILTER -> {
                    if (!(primary instanceof NbtValue.NbtCompound cmp) || !segs.isEmpty()) return null;
                    raw.append(formatSnbt(cmp));
                    segs.add(new CompiledPath.PathSegment.FilteredCompound(cmp.entries()));
                }
                case SEG_MATCH_OBJECT -> {
                    if (!(primary instanceof String key) || !(secondary instanceof NbtValue.NbtCompound cmp)) {
                        return null;
                    }
                    if (!segs.isEmpty()) raw.append('.');
                    raw.append(formatKey(key, quoted)).append(formatSnbt(cmp));
                    segs.add(new CompiledPath.PathSegment.FieldKey(key));
                    segs.add(new CompiledPath.PathSegment.FilteredCompound(cmp.entries()));
                }
                case SEG_MATCH_ELEMENT -> {
                    if (!(primary instanceof NbtValue.NbtCompound cmp)) return null;
                    raw.append('[').append(formatSnbt(cmp)).append(']');
                    segs.add(new CompiledPath.PathSegment.FilteredList(cmp.entries()));
                }
                default -> {
                    return null;
                }
            }
        }
        return new CompiledPath(segs, raw.toString());
    }

    /** Formats an NBT path field key, quoting whenever {@code preferQuoted} or required by Vanilla syntax. */
    public static String formatKey(String key, boolean preferQuoted) {
        Objects.requireNonNull(key, "key");
        boolean needsQuote = preferQuoted || key.isEmpty();
        if (!needsQuote) {
            for (int i = 0, len = key.length(); i < len; i++) {
                char c = key.charAt(i);
                if (c <= ' ' || Character.isWhitespace(c)
                        || c == '"' || c == '\'' || c == '.' || c == ','
                        || c == '[' || c == ']' || c == '{' || c == '}') {
                    needsQuote = true;
                    break;
                }
            }
        }
        if (!needsQuote) {
            return key;
        }
        StringBuilder sb = new StringBuilder(key.length() + 4);
        sb.append('"');
        for (int i = 0, len = key.length(); i < len; i++) {
            char c = key.charAt(i);
            if (c == '"' || c == '\\') {
                sb.append('\\');
            }
            sb.append(c);
        }
        sb.append('"');
        return sb.toString();
    }

    /** Formats an IR {@link NbtValue} as valid canonical Vanilla SNBT. */
    public static String formatSnbt(NbtValue val) {
        return switch (val) {
            case NbtValue.NbtByte b -> b.value() + "b";
            case NbtValue.NbtShort s -> s.value() + "s";
            case NbtValue.NbtInt i -> Integer.toString(i.value());
            case NbtValue.NbtLong l -> l.value() + "L";
            case NbtValue.NbtFloat f -> f.value() + "f";
            case NbtValue.NbtDouble d -> d.value() + "d";
            case NbtValue.NbtString s -> formatKey(s.value(), true);
            case NbtValue.NbtIntArray a -> {
                StringBuilder sb = new StringBuilder("[I;");
                int[] vs = a.values();
                for (int i = 0; i < vs.length; i++) {
                    if (i > 0) sb.append(',');
                    sb.append(vs[i]);
                }
                yield sb.append(']').toString();
            }
            case NbtValue.NbtDoubleArray a -> {
                StringBuilder sb = new StringBuilder("[");
                double[] vs = a.values();
                for (int i = 0; i < vs.length; i++) {
                    if (i > 0) sb.append(',');
                    sb.append(vs[i]).append('d');
                }
                yield sb.append(']').toString();
            }
            case NbtValue.NbtCompound c -> {
                StringBuilder sb = new StringBuilder("{");
                boolean first = true;
                for (var e : c.entries().entrySet()) {
                    if (!first) sb.append(',');
                    first = false;
                    sb.append(formatKey(e.getKey(), false)).append(':').append(formatSnbt(e.getValue()));
                }
                yield sb.append('}').toString();
            }
            case NbtValue.NbtList l -> {
                StringBuilder sb = new StringBuilder("[");
                if (l.isByteArray()) sb.append("B;");
                else if (l.isLongArray()) sb.append("L;");
                List<NbtValue> elems = l.elements();
                for (int i = 0; i < elems.size(); i++) {
                    if (i > 0) sb.append(',');
                    sb.append(formatSnbt(elems.get(i)));
                }
                yield sb.append(']').toString();
            }
        };
    }
}
