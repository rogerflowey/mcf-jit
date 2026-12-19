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

    default boolean asBoolean() {
        return asInt() != 0;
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
     */
    default int dataGetResult(double scale) {
        if (this instanceof NbtByte b) return (int) Math.floor(b.value() * scale);
        if (this instanceof NbtShort s) return (int) Math.floor(s.value() * scale);
        if (this instanceof NbtInt i) return (int) Math.floor(i.value() * scale);
        if (this instanceof NbtLong l) return (int) Math.floor(l.value() * scale);
        if (this instanceof NbtFloat f) return (int) Math.floor(f.value() * scale);
        if (this instanceof NbtDouble d) return (int) Math.floor(d.value() * scale);
        if (this instanceof NbtString s) return s.value().length();
        if (this instanceof NbtList l) return l.elements().size();
        if (this instanceof NbtCompound c) return c.entries().size();
        if (this instanceof NbtIntArray a) return a.values().length;
        if (this instanceof NbtDoubleArray a) return a.values().length;
        throw new IllegalStateException("Unhandled NbtValue: " + this);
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

        public NbtList() {
            this.elements = new ArrayList<>();
        }

        public NbtList(List<NbtValue> elements) {
            this.elements = new ArrayList<>(elements);
        }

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
            NbtList copy = new NbtList();
            for (NbtValue v : elements) {
                copy.elements.add(v.deepCopy());
            }
            return copy;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof NbtList other)) return false;
            return Objects.equals(this.elements, other.elements);
        }

        @Override
        public int hashCode() {
            return Objects.hashCode(elements);
        }

        @Override
        public String toString() {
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
        private final String s;
        int pos;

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
            expect('{');
            NbtCompound cmp = new NbtCompound();
            skipWs();
            if (!eof() && peek() == '}') {
                pos++;
                return cmp;
            }
            while (!eof()) {
                skipWs();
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
        }

        NbtValue parseListOrArray() {
            expect('[');
            skipWs();
            if (pos + 1 < s.length() && s.charAt(pos + 1) == ';' && (peek() == 'I' || peek() == 'B' || peek() == 'L')) {
                char kind = peek();
                pos += 2;
                List<Integer> ints = new ArrayList<>();
                skipWs();
                if (!eof() && peek() == ']') { pos++; return new NbtIntArray(new int[0]); }
                while (!eof()) {
                    NbtValue v = parseValue();
                    ints.add(v.asInt());
                    skipWs();
                    if (!eof() && peek() == ',') {
                        pos++;
                    } else {
                        expect(']');
                        break;
                    }
                }
                if (kind == 'I') {
                    return new NbtIntArray(ints.stream().mapToInt(Integer::intValue).toArray());
                }
                NbtList list = new NbtList();
                for (int i : ints) list.add(new NbtInt(i));
                return list;
            }
            NbtList list = new NbtList();
            if (!eof() && peek() == ']') {
                pos++;
                return list;
            }
            while (!eof()) {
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
