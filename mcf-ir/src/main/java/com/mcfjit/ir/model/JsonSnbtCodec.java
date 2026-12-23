package com.mcfjit.ir.model;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Pure-Java unified JSON + Minecraft inline SNBT parser and canonical RFC-8259 JSON serializer.
 * <p>
 * Lives in {@code com.mcfjit.ir.model} so both {@code :mcf-ir} and downstream Minecraft adapters
 * can parse inline SNBT predicates into canonical JSON trees without depending on {@code ir.parser}.
 */
public final class JsonSnbtCodec {

    private JsonSnbtCodec() {}

    /**
     * Parses BOTH standard JSON and Minecraft inline SNBT (unquoted keys, single quotes,
     * numeric suffixes {@code b/s/l/f/d}, hex/binary literals, trailing commas) into a canonical
     * Java value tree ({@code Map<String, Object>}, {@code List<Object>}, {@code String},
     * {@code Boolean}, {@code Number}).
     */
    public static Object parseJsonOrSnbt(String input) {
        JsonSnbtParser p = new JsonSnbtParser(input);
        Object val = p.parseValue();
        p.skipWs();
        if (!p.eof()) {
            throw new IllegalArgumentException("Trailing content at pos " + p.pos);
        }
        return val;
    }

    /** Serializes a canonical Java JSON tree back into compact RFC-8259 JSON. */
    public static String toJsonString(Object node) {
        StringBuilder sb = new StringBuilder();
        writeJson(sb, node);
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private static void writeJson(StringBuilder sb, Object node) {
        if (node == null) {
            sb.append("null");
        } else if (node instanceof Boolean b) {
            sb.append(b ? "true" : "false");
        } else if (node instanceof Number n) {
            sb.append(n);
        } else if (node instanceof String s) {
            writeJsonString(sb, s);
        } else if (node instanceof Map<?, ?> m) {
            sb.append('{');
            boolean first = true;
            for (var e : ((Map<String, Object>) m).entrySet()) {
                if (!first) sb.append(',');
                first = false;
                writeJsonString(sb, e.getKey());
                sb.append(':');
                writeJson(sb, e.getValue());
            }
            sb.append('}');
        } else if (node instanceof List<?> list) {
            sb.append('[');
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) sb.append(',');
                writeJson(sb, list.get(i));
            }
            sb.append(']');
        } else {
            writeJsonString(sb, String.valueOf(node));
        }
    }

    private static void writeJsonString(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }

    private static final class JsonSnbtParser {
        private static final int MAX_DEPTH = 512;
        private final String s;
        private final int len;
        int pos;
        private int depth;

        JsonSnbtParser(String s) {
            this.s = Objects.requireNonNull(s, "input");
            this.len = s.length();
            this.pos = 0;
        }

        boolean eof() { return pos >= len; }
        char peek() { return s.charAt(pos); }

        void skipWs() {
            while (pos < len) {
                char c = s.charAt(pos);
                if (Character.isWhitespace(c) || c == '\uFEFF') {
                    pos++;
                } else {
                    break;
                }
            }
        }

        Object parseValue() {
            skipWs();
            if (eof()) throw new IllegalArgumentException("Unexpected EOF");
            char c = peek();
            if (c == '{') return parseObject();
            if (c == '[') return parseArray();
            if (c == '"' || c == '\'') return parseQuotedString();
            return parseLiteralOrNumber();
        }

        Map<String, Object> parseObject() {
            if (++depth > MAX_DEPTH) {
                throw new IllegalArgumentException("JSON/SNBT nesting depth exceeds " + MAX_DEPTH);
            }
            try {
                expect('{');
                Map<String, Object> map = new LinkedHashMap<>();
                skipWs();
                if (!eof() && peek() == '}') {
                    pos++;
                    return map;
                }
                while (true) {
                    skipWs();
                    if (eof()) throw new IllegalArgumentException("Unterminated object at pos " + pos);
                    String key = (peek() == '"' || peek() == '\'') ? parseQuotedString() : parseUnquotedKey();
                    skipWs();
                    expect(':');
                    Object val = parseValue();
                    map.put(key, val);
                    skipWs();
                    if (!eof() && peek() == ',') {
                        pos++;
                        skipWs();
                        if (!eof() && peek() == '}') {
                            pos++;
                            break;
                        }
                    } else {
                        expect('}');
                        break;
                    }
                }
                return map;
            } finally {
                depth--;
            }
        }

        List<Object> parseArray() {
            if (++depth > MAX_DEPTH) {
                throw new IllegalArgumentException("JSON/SNBT nesting depth exceeds " + MAX_DEPTH);
            }
            try {
                expect('[');
                skipWs();
                // Skip SNBT typed array prefix `[B;`, `[I;`, `[L;`
                if (pos + 1 < len && s.charAt(pos + 1) == ';'
                        && (peek() == 'B' || peek() == 'I' || peek() == 'L')) {
                    pos += 2;
                    skipWs();
                }
                List<Object> list = new ArrayList<>();
                if (!eof() && peek() == ']') {
                    pos++;
                    return list;
                }
                while (true) {
                    skipWs();
                    if (eof()) throw new IllegalArgumentException("Unterminated array at pos " + pos);
                    list.add(parseValue());
                    skipWs();
                    if (!eof() && peek() == ',') {
                        pos++;
                        skipWs();
                        if (!eof() && peek() == ']') {
                            pos++;
                            break;
                        }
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
            while (pos < len) {
                char c = s.charAt(pos++);
                if (c == quote) return sb.toString();
                if (c == '\\' && pos < len) {
                    char esc = s.charAt(pos++);
                    switch (esc) {
                        case '"', '\'', '\\', '/' -> sb.append(esc);
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 'u' -> {
                            if (pos + 4 > len) throw new IllegalArgumentException("Bad unicode escape");
                            int code = Integer.parseInt(s.substring(pos, pos + 4), 16);
                            pos += 4;
                            sb.append((char) code);
                        }
                        default -> sb.append(esc);
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException("Unterminated string");
        }

        String parseUnquotedKey() {
            int start = pos;
            while (pos < len) {
                char c = s.charAt(pos);
                if (c == ':' || c == '}' || c == ',' || Character.isWhitespace(c)) break;
                pos++;
            }
            if (pos == start) throw new IllegalArgumentException("Empty key at pos " + pos);
            return s.substring(start, pos);
        }

        Object parseLiteralOrNumber() {
            int start = pos;
            while (pos < len) {
                char c = s.charAt(pos);
                if (c == ',' || c == '}' || c == ']' || Character.isWhitespace(c)) break;
                pos++;
            }
            String tok = s.substring(start, pos);
            if (tok.isEmpty()) throw new IllegalArgumentException("Empty token at pos " + start);
            if ("true".equals(tok)) return Boolean.TRUE;
            if ("false".equals(tok)) return Boolean.FALSE;
            if ("null".equals(tok)) return null;
            if (tok.indexOf('(') >= 0 || tok.indexOf(')') >= 0) {
                throw new IllegalArgumentException("Unsupported SNBT operation token: " + tok);
            }
            Number num = tryParseSnbtNumber(tok);
            if (num != null) {
                return num;
            }
            if (looksLikeSnbtNumber(tok)) {
                throw new IllegalArgumentException("Unlossless SNBT numeric literal: " + tok);
            }
            return tok;
        }

        private static boolean looksLikeSnbtNumber(String tok) {
            int i = 0;
            if (i < tok.length() && (tok.charAt(i) == '+' || tok.charAt(i) == '-')) i++;
            if (i >= tok.length()) return false;
            char c = tok.charAt(i);
            return (c >= '0' && c <= '9') || c == '.';
        }

        private static Number tryParseSnbtNumber(String tok) {
            if (tok.isEmpty()) return null;
            boolean neg = false;
            int i = 0;
            char c0 = tok.charAt(0);
            if (c0 == '-') { neg = true; i = 1; }
            else if (c0 == '+') { i = 1; }
            if (i >= tok.length()) return null;

            String body = tok.substring(i);
            if (body.length() >= 3 && body.charAt(0) == '0'
                    && (body.charAt(1) == 'x' || body.charAt(1) == 'X' || body.charAt(1) == 'b' || body.charAt(1) == 'B')) {
                int radix = (body.charAt(1) == 'x' || body.charAt(1) == 'X') ? 16 : 2;
                String rest = body.substring(2);
                char suffix = 0;
                char last = rest.charAt(rest.length() - 1);
                if (radix == 2 && (last == 'b' || last == 'B' || last == 's' || last == 'S' || last == 'i' || last == 'I' || last == 'l' || last == 'L')) {
                    suffix = Character.toLowerCase(last);
                    rest = rest.substring(0, rest.length() - 1);
                } else if (radix == 16 && (last == 's' || last == 'S' || last == 'i' || last == 'I' || last == 'l' || last == 'L')) {
                    suffix = Character.toLowerCase(last);
                    rest = rest.substring(0, rest.length() - 1);
                }
                if (rest.isEmpty() || rest.startsWith("_") || rest.endsWith("_")) return null;
                String clean = rest.replace("_", "");
                if (clean.isEmpty()) return null;
                try {
                    long parsed = Long.parseLong(neg ? "-" + clean : clean, radix);
                    return coerceIntSuffix(parsed, suffix);
                } catch (NumberFormatException ignored) {
                    return null;
                }
            }

            char last = body.charAt(body.length() - 1);
            char suffix = 0;
            String numPart = body;
            if (body.length() >= 2 && (last == 'b' || last == 'B' || last == 's' || last == 'S'
                    || last == 'i' || last == 'I' || last == 'l' || last == 'L'
                    || last == 'f' || last == 'F' || last == 'd' || last == 'D')) {
                suffix = Character.toLowerCase(last);
                numPart = body.substring(0, body.length() - 1);
            }
            if (numPart.isEmpty() || numPart.startsWith("_") || numPart.endsWith("_")) return null;
            String clean = numPart.replace("_", "");
            if (clean.isEmpty()) return null;
            String signed = neg ? "-" + clean : clean;
            try {
                if (suffix == 'f') return Float.parseFloat(signed);
                if (suffix == 'd') return Double.parseDouble(signed);
                if (suffix == 0 && (clean.indexOf('.') >= 0 || clean.indexOf('e') >= 0 || clean.indexOf('E') >= 0)) {
                    return Double.parseDouble(signed);
                }
                long parsed = Long.parseLong(signed);
                return coerceIntSuffix(parsed, suffix);
            } catch (NumberFormatException ignored) {
                return null;
            }
        }

        private static Number coerceIntSuffix(long val, char suffix) {
            return switch (suffix) {
                case 'b' -> (val >= Byte.MIN_VALUE && val <= Byte.MAX_VALUE) ? (byte) val : null;
                case 's' -> (val >= Short.MIN_VALUE && val <= Short.MAX_VALUE) ? (short) val : null;
                case 'i' -> (val >= Integer.MIN_VALUE && val <= Integer.MAX_VALUE) ? (int) val : null;
                default -> val;
            };
        }

        void expect(char expected) {
            if (pos >= len || s.charAt(pos) != expected) {
                throw new IllegalArgumentException("Expected '" + expected + "' at pos " + pos);
            }
            pos++;
        }
    }
}
