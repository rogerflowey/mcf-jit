package com.mcfjit.ir.parser;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimal zero-dependency JSON parser used for datapack {@code tags/function/*.json}
 * and {@code predicate/*.json} files.
 */
final class MiniJson {

    static final int MAX_DEPTH = 512;

    private final String s;
    private int pos;
    private int depth;

    private MiniJson(String s) {
        this.s = s;
        this.pos = 0;
    }

    static Object parse(String json) {
        MiniJson p = new MiniJson(json);
        Object val = p.parseValue();
        p.skipWs();
        if (p.pos < p.s.length()) {
            throw new IllegalArgumentException("Trailing JSON content at pos " + p.pos);
        }
        return val;
    }

    private void skipWs() {
        while (pos < s.length() && (Character.isWhitespace(s.charAt(pos)) || s.charAt(pos) == '\uFEFF')) pos++;
    }

    private Object parseValue() {
        skipWs();
        if (pos >= s.length()) throw new IllegalArgumentException("Unexpected EOF in JSON");
        char c = s.charAt(pos);
        return switch (c) {
            case '{' -> parseObject();
            case '[' -> parseArray();
            case '"' -> parseString();
            case 't' -> { expectLiteral("true"); yield Boolean.TRUE; }
            case 'f' -> { expectLiteral("false"); yield Boolean.FALSE; }
            case 'n' -> { expectLiteral("null"); yield null; }
            default -> parseNumber();
        };
    }

    private Map<String, Object> parseObject() {
        if (++depth > MAX_DEPTH) {
            throw new IllegalArgumentException("JSON nesting depth exceeds " + MAX_DEPTH);
        }
        try {
            pos++; // '{'
            Map<String, Object> map = new LinkedHashMap<>();
            skipWs();
            if (pos < s.length() && s.charAt(pos) == '}') {
                pos++;
                return map;
            }
            while (true) {
                skipWs();
                if (pos >= s.length()) throw new IllegalArgumentException("Unterminated JSON object at pos " + pos);
                String key = parseString();
                skipWs();
                expect(':');
                Object val = parseValue();
                map.put(key, val);
                skipWs();
                if (pos < s.length() && s.charAt(pos) == ',') {
                    pos++;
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

    private List<Object> parseArray() {
        if (++depth > MAX_DEPTH) {
            throw new IllegalArgumentException("JSON nesting depth exceeds " + MAX_DEPTH);
        }
        try {
            pos++; // '['
            List<Object> list = new ArrayList<>();
            skipWs();
            if (pos < s.length() && s.charAt(pos) == ']') {
                pos++;
                return list;
            }
            while (true) {
                skipWs();
                if (pos >= s.length()) throw new IllegalArgumentException("Unterminated JSON array at pos " + pos);
                list.add(parseValue());
                skipWs();
                if (pos < s.length() && s.charAt(pos) == ',') {
                    pos++;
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

    private String parseString() {
        expect('"');
        StringBuilder sb = new StringBuilder();
        while (pos < s.length()) {
            char c = s.charAt(pos++);
            if (c == '"') return sb.toString();
            if (c == '\\' && pos < s.length()) {
                char esc = s.charAt(pos++);
                switch (esc) {
                    case '"', '\\', '/' -> sb.append(esc);
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'u' -> {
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
        throw new IllegalArgumentException("Unterminated JSON string");
    }

    private Number parseNumber() {
        int start = pos;
        if (pos < s.length() && s.charAt(pos) == '-') pos++;
        while (pos < s.length() && Character.isDigit(s.charAt(pos))) pos++;
        boolean isFloat = false;
        if (pos < s.length() && s.charAt(pos) == '.') {
            isFloat = true;
            pos++;
            while (pos < s.length() && Character.isDigit(s.charAt(pos))) pos++;
        }
        if (pos < s.length() && (s.charAt(pos) == 'e' || s.charAt(pos) == 'E')) {
            isFloat = true;
            pos++;
            if (pos < s.length() && (s.charAt(pos) == '+' || s.charAt(pos) == '-')) pos++;
            while (pos < s.length() && Character.isDigit(s.charAt(pos))) pos++;
        }
        String raw = s.substring(start, pos);
        return isFloat ? Double.parseDouble(raw) : Long.parseLong(raw);
    }

    private void expect(char expected) {
        if (pos >= s.length() || s.charAt(pos) != expected) {
            throw new IllegalArgumentException("Expected '" + expected + "' at pos " + pos);
        }
        pos++;
    }

    private void expectLiteral(String lit) {
        if (!s.startsWith(lit, pos)) {
            throw new IllegalArgumentException("Expected '" + lit + "' at pos " + pos);
        }
        pos += lit.length();
    }
}
