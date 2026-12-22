package com.mcfjit.ir.model;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Pure MC-version-independent NBT value model with a self-contained SNBT parser.
 */
public sealed interface NbtValue permits
        NbtValue.NbtByte,
        NbtValue.NbtShort,
        NbtValue.NbtInt,
        NbtValue.NbtLong,
        NbtValue.NbtFloat,
        NbtValue.NbtDouble,
        NbtValue.NbtString,
        NbtValue.NbtCompound,
        NbtValue.NbtList,
        NbtValue.NbtIntArray,
        NbtValue.NbtDoubleArray {

    NbtValue deepCopy();

    default boolean isNumeric() {
        return this instanceof NbtByte || this instanceof NbtShort
                || this instanceof NbtInt || this instanceof NbtLong
                || this instanceof NbtFloat || this instanceof NbtDouble;
    }

    default double asDouble() {
        if (this instanceof NbtByte b) return b.value();
        if (this instanceof NbtShort s) return s.value();
        if (this instanceof NbtInt i) return i.value();
        if (this instanceof NbtLong l) return l.value();
        if (this instanceof NbtFloat f) return f.value();
        if (this instanceof NbtDouble d) return d.value();
        if (this instanceof NbtString s) return Double.parseDouble(s.value());
        return 0.0;
    }

    default int asInt() {
        if (this instanceof NbtByte b) return b.value();
        if (this instanceof NbtShort s) return s.value();
        if (this instanceof NbtInt i) return i.value();
        if (this instanceof NbtLong l) return (int) l.value();
        if (this instanceof NbtFloat f) return (int) f.value();
        if (this instanceof NbtDouble d) return (int) d.value();
        if (this instanceof NbtString s) return Integer.parseInt(s.value());
        return 0;
    }

    default long asLong() {
        if (this instanceof NbtByte b) return b.value();
        if (this instanceof NbtShort s) return s.value();
        if (this instanceof NbtInt i) return i.value();
        if (this instanceof NbtLong l) return l.value();
        if (this instanceof NbtFloat f) return (long) f.value();
        if (this instanceof NbtDouble d) return (long) d.value();
        if (this instanceof NbtString s) return Long.parseLong(s.value());
        return 0L;
    }

    default boolean asBoolean() {
        return asInt() != 0;
    }

    /** Formats this NBT value as canonical Vanilla SNBT. */
    default String toSnbt() {
        StringBuilder sb = new StringBuilder();
        appendSnbt(sb);
        return sb.toString();
    }

    default void appendSnbt(StringBuilder sb) {
        switch (this) {
            case NbtByte b -> sb.append(b.value()).append('b');
            case NbtShort s -> sb.append(s.value()).append('s');
            case NbtInt i -> sb.append(i.value());
            case NbtLong l -> sb.append(l.value()).append('L');
            case NbtFloat f -> sb.append(f.value()).append('f');
            case NbtDouble d -> sb.append(d.value()).append('d');
            case NbtString s -> appendQuotedSnbt(sb, s.value());
            case NbtCompound c -> {
                sb.append('{');
                boolean first = true;
                for (Map.Entry<String, NbtValue> e : c.entries().entrySet()) {
                    if (!first) sb.append(',');
                    first = false;
                    appendKeySnbt(sb, e.getKey());
                    sb.append(':');
                    e.getValue().appendSnbt(sb);
                }
                sb.append('}');
            }
            case NbtList l -> {
                sb.append('[');
                if (l.isByteArray()) sb.append("B;");
                else if (l.isLongArray()) sb.append("L;");
                List<NbtValue> elems = l.elements();
                for (int i = 0; i < elems.size(); i++) {
                    if (i > 0) sb.append(',');
                    elems.get(i).appendSnbt(sb);
                }
                sb.append(']');
            }
            case NbtIntArray ia -> {
                sb.append("[I;");
                int[] vals = ia.values();
                for (int i = 0; i < vals.length; i++) {
                    if (i > 0) sb.append(',');
                    sb.append(vals[i]);
                }
                sb.append(']');
            }
            case NbtDoubleArray da -> {
                sb.append('[');
                double[] vals = da.values();
                for (int i = 0; i < vals.length; i++) {
                    if (i > 0) sb.append(',');
                    sb.append(vals[i]).append('d');
                }
                sb.append(']');
            }
        }
    }

    private static void appendKeySnbt(StringBuilder sb, String key) {
        if (!key.isEmpty()) {
            boolean simple = true;
            for (int i = 0; i < key.length(); i++) {
                char c = key.charAt(i);
                if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                        || (c >= '0' && c <= '9') || c == '_' || c == '.' || c == '+' || c == '-')) {
                    simple = false;
                    break;
                }
            }
            if (simple) {
                sb.append(key);
                return;
            }
        }
        appendQuotedSnbt(sb, key);
    }

    private static void appendQuotedSnbt(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' || c == '"') sb.append('\\');
            sb.append(c);
        }
        sb.append('"');
    }

    default String asString() {
        if (this instanceof NbtString s) return s.value();
        if (this instanceof NbtByte b) return Byte.toString(b.value());
        if (this instanceof NbtShort s) return Short.toString(s.value());
        if (this instanceof NbtInt i) return Integer.toString(i.value());
        if (this instanceof NbtLong l) return Long.toString(l.value());
        if (this instanceof NbtFloat f) return Float.toString(f.value());
        if (this instanceof NbtDouble d) return Double.toString(d.value());
        return toString();
    }

    /**
     * Vanilla {@code data get} integer result when scaling/reading an NBT tag.
     * Treats {@link Double#NaN} as "no scale specified" (identity scale {@code 1.0}).
     */
    default int dataGetResult(double scale) {
        double effScale = Double.isNaN(scale) ? 1.0 : scale;
        return switch (this) {
            case NbtByte b -> (int) Math.floor(b.value() * effScale);
            case NbtShort s -> (int) Math.floor(s.value() * effScale);
            case NbtInt i -> (int) Math.floor(i.value() * effScale);
            case NbtLong l -> (int) Math.floor(l.value() * effScale);
            case NbtFloat f -> (int) Math.floor(f.value() * effScale);
            case NbtDouble d -> (int) Math.floor(d.value() * effScale);
            case NbtString s -> s.value().length();
            case NbtList l -> l.elements().size();
            case NbtCompound c -> c.entries().size();
            case NbtIntArray a -> a.values().length;
            case NbtDoubleArray a -> a.values().length;
        };
    }

    record NbtByte(byte value) implements NbtValue {
        @Override public NbtValue deepCopy() { return this; }
        public static NbtByte of(boolean v) { return new NbtByte((byte) (v ? 1 : 0)); }
    }

    record NbtShort(short value) implements NbtValue {
        @Override public NbtValue deepCopy() { return this; }
    }

    record NbtInt(int value) implements NbtValue {
        @Override public NbtValue deepCopy() { return this; }
    }

    record NbtLong(long value) implements NbtValue {
        @Override public NbtValue deepCopy() { return this; }
    }

    record NbtFloat(float value) implements NbtValue {
        @Override public NbtValue deepCopy() { return this; }
    }

    record NbtDouble(double value) implements NbtValue {
        @Override public NbtValue deepCopy() { return this; }
    }

    record NbtString(String value) implements NbtValue {
        public NbtString { Objects.requireNonNull(value, "value"); }
        @Override public NbtValue deepCopy() { return this; }
    }

    final class NbtCompound implements NbtValue {
        private final LinkedHashMap<String, NbtValue> entries;

        public NbtCompound() {
            this.entries = new LinkedHashMap<>();
        }

        public NbtCompound(Map<String, NbtValue> entries) {
            this.entries = new LinkedHashMap<>(entries);
        }

        public Map<String, NbtValue> entries() {
            return Collections.unmodifiableMap(entries);
        }

        public NbtValue get(String key) {
            return entries.get(key);
        }

        public boolean contains(String key) {
            return entries.containsKey(key);
        }

        public void put(String key, NbtValue value) {
            entries.put(Objects.requireNonNull(key), Objects.requireNonNull(value));
        }

        public NbtValue remove(String key) {
            return entries.remove(key);
        }

        public void mergeFrom(NbtCompound other) {
            for (Map.Entry<String, NbtValue> e : other.entries.entrySet()) {
                NbtValue existing = entries.get(e.getKey());
                if (existing instanceof NbtCompound ec && e.getValue() instanceof NbtCompound oc) {
                    ec.mergeFrom(oc);
                } else {
                    entries.put(e.getKey(), e.getValue().deepCopy());
                }
            }
        }

        public boolean matchesFilter(Map<String, NbtValue> filter) {
            for (Map.Entry<String, NbtValue> e : filter.entrySet()) {
                NbtValue actual = entries.get(e.getKey());
                if (actual == null) return false;
                if (actual instanceof NbtCompound ac && e.getValue() instanceof NbtCompound fc) {
                    if (!ac.matchesFilter(fc.entries)) return false;
                } else if (!actual.equals(e.getValue())) {
                    return false;
                }
            }
            return true;
        }

        @Override
        public NbtCompound deepCopy() {
            NbtCompound copy = new NbtCompound();
            for (Map.Entry<String, NbtValue> e : entries.entrySet()) {
                copy.entries.put(e.getKey(), e.getValue().deepCopy());
            }
            return copy;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof NbtCompound other)) return false;
            return Objects.equals(this.entries, other.entries);
        }

        @Override
        public int hashCode() {
            return Objects.hashCode(entries);
        }

        @Override
        public String toString() {
            return entries.toString();
        }
    }

    final class NbtList implements NbtValue {
        private final ArrayList<NbtValue> elements;
        private final char typedArrayKind; // 0 = regular list, 'B' = byte array [B;], 'L' = long array [L;]

        public NbtList() {
            this.elements = new ArrayList<>();
            this.typedArrayKind = 0;
        }

        public NbtList(List<NbtValue> elements) {
            this.elements = new ArrayList<>(elements);
            this.typedArrayKind = 0;
        }

        private NbtList(List<NbtValue> elements, char typedArrayKind) {
            this.elements = new ArrayList<>(elements);
            this.typedArrayKind = typedArrayKind;
        }

        public static NbtList byteArray(byte[] values) {
            List<NbtValue> elems = new ArrayList<>(values.length);
            for (byte b : values) elems.add(new NbtByte(b));
            return new NbtList(elems, 'B');
        }

        public static NbtList longArray(long[] values) {
            List<NbtValue> elems = new ArrayList<>(values.length);
            for (long l : values) elems.add(new NbtLong(l));
            return new NbtList(elems, 'L');
        }

        public boolean isByteArray() { return typedArrayKind == 'B'; }
        public boolean isLongArray() { return typedArrayKind == 'L'; }
        public char typedArrayKind() { return typedArrayKind; }

        public List<NbtValue> elements() {
            return Collections.unmodifiableList(elements);
        }

        public List<NbtValue> mutableElements() {
            return elements;
        }

        public int size() {
            return elements.size();
        }

        public NbtValue get(int idx) {
            return elements.get(idx);
        }

        public void add(NbtValue v) {
            elements.add(Objects.requireNonNull(v));
        }

        @Override
        public NbtList deepCopy() {
            NbtList copy = new NbtList(List.of(), typedArrayKind);
            for (NbtValue v : elements) {
                copy.elements.add(v.deepCopy());
            }
            return copy;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof NbtList other)) return false;
            return this.typedArrayKind == other.typedArrayKind
                    && Objects.equals(this.elements, other.elements);
        }

        @Override
        public int hashCode() {
            return Objects.hash(typedArrayKind, elements);
        }

        @Override
        public String toString() {
            if (typedArrayKind != 0) {
                String inner = elements.toString();
                return "[" + typedArrayKind + ";" + inner.substring(1);
            }
            return elements.toString();
        }
    }

    final class NbtIntArray implements NbtValue {
        private final int[] values;

        public NbtIntArray(int[] values) {
            this.values = Arrays.copyOf(values, values.length);
        }

        public int[] values() {
            return Arrays.copyOf(values, values.length);
        }

        @Override
        public NbtIntArray deepCopy() {
            return new NbtIntArray(values);
        }

        @Override
        public boolean equals(Object o) {
            return this == o || (o instanceof NbtIntArray other && Arrays.equals(values, other.values));
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(values);
        }

        @Override
        public String toString() {
            return Arrays.toString(values);
        }
    }

    final class NbtDoubleArray implements NbtValue {
        private final double[] values;

        public NbtDoubleArray(double[] values) {
            this.values = Arrays.copyOf(values, values.length);
        }

        public double[] values() {
            return Arrays.copyOf(values, values.length);
        }

        @Override
        public NbtDoubleArray deepCopy() {
            return new NbtDoubleArray(values);
        }

        @Override
        public boolean equals(Object o) {
            return this == o || (o instanceof NbtDoubleArray other && Arrays.equals(values, other.values));
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(values);
        }

        @Override
        public String toString() {
            return Arrays.toString(values);
        }
    }

    // ---- Lightweight SNBT Parser ----

    static NbtValue parseSnbt(String snbt) {
        SnbtParser p = new SnbtParser(snbt);
        NbtValue v = p.parseValue();
        p.skipWs();
        if (!p.eof()) {
            throw new IllegalArgumentException("Trailing SNBT content at pos " + p.pos + " in: " + snbt);
        }
        return v;
    }

    final class SnbtParser {
        static final int MAX_DEPTH = 512;
        private final String s;
        int pos;
        private int depth;

        SnbtParser(String s) {
            this.s = Objects.requireNonNull(s);
            this.pos = 0;
        }

        boolean eof() { return pos >= s.length(); }
        char peek() { return s.charAt(pos); }

        void skipWs() {
            while (!eof() && Character.isWhitespace(peek())) pos++;
        }

        NbtValue parseValue() {
            skipWs();
            if (eof()) throw new IllegalArgumentException("Unexpected EOF in SNBT: " + s);
            char c = peek();
            if (c == '{') return parseCompound();
            if (c == '[') return parseListOrArray();
            if (c == '"' || c == '\'') return new NbtString(parseQuotedString());
            return parsePrimitiveOrUnquoted();
        }

        NbtCompound parseCompound() {
            if (++depth > MAX_DEPTH) {
                throw new IllegalArgumentException("SNBT nesting depth exceeds " + MAX_DEPTH);
            }
            try {
                expect('{');
                NbtCompound cmp = new NbtCompound();
                skipWs();
                if (!eof() && peek() == '}') {
                    pos++;
                    return cmp;
                }
                while (true) {
                    skipWs();
                    if (eof()) throw new IllegalArgumentException("Unterminated compound in SNBT: " + s);
                    String key = (peek() == '"' || peek() == '\'') ? parseQuotedString() : parseUnquotedKey();
                    skipWs();
                    expect(':');
                    NbtValue val = parseValue();
                    cmp.put(key, val);
                    skipWs();
                    if (!eof() && peek() == ',') {
                        pos++;
                        skipWs();
                        if (!eof() && peek() == '}') { pos++; break; }
                    } else {
                        expect('}');
                        break;
                    }
                }
                return cmp;
            } finally {
                depth--;
            }
        }

        NbtValue parseListOrArray() {
            if (++depth > MAX_DEPTH) {
                throw new IllegalArgumentException("SNBT nesting depth exceeds " + MAX_DEPTH);
            }
            try {
                expect('[');
                skipWs();
                if (pos + 1 < s.length() && s.charAt(pos + 1) == ';' && (peek() == 'I' || peek() == 'B' || peek() == 'L')) {
                    char kind = peek();
                    pos += 2;
                    skipWs();
                    if (!eof() && peek() == ']') {
                        pos++;
                        return switch (kind) {
                            case 'I' -> new NbtIntArray(new int[0]);
                            case 'B' -> NbtList.byteArray(new byte[0]);
                            case 'L' -> NbtList.longArray(new long[0]);
                            default -> throw new IllegalStateException();
                        };
                    }
                    List<NbtValue> rawElems = new ArrayList<>();
                    while (true) {
                        skipWs();
                        if (eof()) throw new IllegalArgumentException("Unterminated typed array in SNBT: " + s);
                        rawElems.add(parseValue());
                        skipWs();
                        if (!eof() && peek() == ',') {
                            pos++;
                            skipWs();
                            if (!eof() && peek() == ']') { pos++; break; }
                        } else {
                            expect(']');
                            break;
                        }
                    }
                    return switch (kind) {
                        case 'I' -> {
                            int[] arr = new int[rawElems.size()];
                            for (int i = 0; i < rawElems.size(); i++) arr[i] = rawElems.get(i).asInt();
                            yield new NbtIntArray(arr);
                        }
                        case 'B' -> {
                            byte[] arr = new byte[rawElems.size()];
                            for (int i = 0; i < rawElems.size(); i++) arr[i] = (byte) rawElems.get(i).asLong();
                            yield NbtList.byteArray(arr);
                        }
                        case 'L' -> {
                            long[] arr = new long[rawElems.size()];
                            for (int i = 0; i < rawElems.size(); i++) arr[i] = rawElems.get(i).asLong();
                            yield NbtList.longArray(arr);
                        }
                        default -> throw new IllegalStateException();
                    };
                }
                NbtList list = new NbtList();
                if (!eof() && peek() == ']') {
                    pos++;
                    return list;
                }
                while (true) {
                    skipWs();
                    if (eof()) throw new IllegalArgumentException("Unterminated list in SNBT: " + s);
                    list.add(parseValue());
                    skipWs();
                    if (!eof() && peek() == ',') {
                        pos++;
                        skipWs();
                        if (!eof() && peek() == ']') { pos++; break; }
                    } else {
                        expect(']');
                        break;
                    }
                }
                return list;
            } finally {
                depth--;
            }
        }

        String parseQuotedString() {
            char quote = s.charAt(pos++);
            StringBuilder sb = new StringBuilder();
            while (!eof()) {
                char c = s.charAt(pos++);
                if (c == '\\' && !eof()) {
                    sb.append(s.charAt(pos++));
                } else if (c == quote) {
                    return sb.toString();
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException("Unterminated string in SNBT: " + s);
        }

        String parseUnquotedKey() {
            int start = pos;
            while (!eof()) {
                char c = peek();
                if (c == ':' || c == '}' || c == ',' || Character.isWhitespace(c)) break;
                pos++;
            }
            return s.substring(start, pos);
        }

        NbtValue parsePrimitiveOrUnquoted() {
            int start = pos;
            while (!eof()) {
                char c = peek();
                if (c == ',' || c == '}' || c == ']' || Character.isWhitespace(c)) break;
                pos++;
            }
            String token = s.substring(start, pos);
            if (token.equals("true")) return new NbtByte((byte) 1);
            if (token.equals("false")) return new NbtByte((byte) 0);
            try {
                if (token.endsWith("b") || token.endsWith("B")) {
                    return new NbtByte(Byte.parseByte(token.substring(0, token.length() - 1)));
                }
                if (token.endsWith("s") || token.endsWith("S")) {
                    return new NbtShort(Short.parseShort(token.substring(0, token.length() - 1)));
                }
                if (token.endsWith("l") || token.endsWith("L")) {
                    return new NbtLong(Long.parseLong(token.substring(0, token.length() - 1)));
                }
                if (token.endsWith("f") || token.endsWith("F")) {
                    return new NbtFloat(Float.parseFloat(token.substring(0, token.length() - 1)));
                }
                if (token.endsWith("d") || token.endsWith("D")) {
                    return new NbtDouble(Double.parseDouble(token.substring(0, token.length() - 1)));
                }
                if (token.indexOf('.') >= 0 || token.indexOf('e') >= 0 || token.indexOf('E') >= 0) {
                    return new NbtDouble(Double.parseDouble(token));
                }
                return new NbtInt(Integer.parseInt(token));
            } catch (NumberFormatException ignored) {
                return new NbtString(token);
            }
        }

        void expect(char expected) {
            if (eof() || peek() != expected) {
                throw new IllegalArgumentException("Expected '" + expected + "' at pos " + pos + " in SNBT: " + s);
            }
            pos++;
        }
    }
}
