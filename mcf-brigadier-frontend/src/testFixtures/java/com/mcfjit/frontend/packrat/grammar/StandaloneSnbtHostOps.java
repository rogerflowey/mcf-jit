package com.mcfjit.frontend.packrat.grammar;

import com.mcfjit.frontend.packrat.core.Dictionary;
import com.mcfjit.frontend.packrat.core.Grammar;
import com.mcfjit.frontend.packrat.core.TrackedInput;
import com.mcfjit.ir.model.NbtValue;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Standalone zero-Minecraft-dependency {@link SnbtHostOps} implementations and convenience
 * grammar builders for unit tests without a live Minecraft {@code TagParser}.
 */
public final class StandaloneSnbtHostOps {

    /** Standalone SNBT syntax dialect shorthand for tests. */
    public enum Dialect {
        COMPAT,
        LEGACY_1_21_1,
        SNBT_2
    }

    /** Standalone MC &lt;1.21.5 ({@code TagParser}) host implementation. */
    public static final SnbtHostOps STANDALONE_LEGACY = new StandaloneLegacyHostOps();

    /** Standalone MC &gt;=1.21.5 / 26.x ({@code SnbtGrammar}) host implementation. */
    public static final SnbtHostOps STANDALONE_SNBT2 = new StandaloneSnbt2HostOps();

    /** Standalone compatibility host (permissive unquoted fallback, lists, and typed arrays). */
    public static final SnbtHostOps STANDALONE_COMPAT = new StandaloneCompatHostOps();

    private StandaloneSnbtHostOps() {}

    /** Maps a standalone {@link Dialect} to its corresponding zero-dependency {@link SnbtHostOps}. */
    public static SnbtHostOps hostOpsForDialect(Dialect dialect) {
        Objects.requireNonNull(dialect, "dialect");
        return switch (dialect) {
            case COMPAT -> STANDALONE_COMPAT;
            case LEGACY_1_21_1 -> STANDALONE_LEGACY;
            case SNBT_2 -> STANDALONE_SNBT2;
        };
    }

    public static <S extends TrackedInput> SnbtPackratGrammar.SnbtRules<S> installSnbt(Dictionary<S> dict) {
        return SnbtPackratGrammar.install(dict, STANDALONE_COMPAT);
    }

    public static <S extends TrackedInput> SnbtPackratGrammar.SnbtRules<S> installSnbt(Dictionary<S> dict, Dialect dialect) {
        return SnbtPackratGrammar.install(dict, hostOpsForDialect(dialect));
    }

    public static <S extends TrackedInput> Grammar<S, NbtValue> createValueGrammar() {
        return SnbtPackratGrammar.createValueGrammar(STANDALONE_COMPAT);
    }

    public static <S extends TrackedInput> Grammar<S, NbtValue> createValueGrammar(Dialect dialect) {
        return SnbtPackratGrammar.createValueGrammar(hostOpsForDialect(dialect));
    }

    public static <S extends TrackedInput> Grammar<S, NbtValue.NbtCompound> createCompoundGrammar() {
        return SnbtPackratGrammar.createCompoundGrammar(STANDALONE_COMPAT);
    }

    public static <S extends TrackedInput> Grammar<S, NbtValue.NbtCompound> createCompoundGrammar(Dialect dialect) {
        return SnbtPackratGrammar.createCompoundGrammar(hostOpsForDialect(dialect));
    }

    public static <S extends TrackedInput> NbtPathPackratGrammar.NbtPathRules<S> installNbtPath(Dictionary<S> dict) {
        return NbtPathPackratGrammar.install(dict, STANDALONE_COMPAT);
    }

    public static <S extends TrackedInput> NbtPathPackratGrammar.NbtPathRules<S> installNbtPath(
            Dictionary<S> dict,
            Dialect dialect
    ) {
        return NbtPathPackratGrammar.install(dict, hostOpsForDialect(dialect));
    }

    public static <S extends TrackedInput> Grammar<S, NbtPathPackratGrammar.ParsedNbtPath> createNbtPathGrammar() {
        return NbtPathPackratGrammar.createGrammar(STANDALONE_COMPAT);
    }

    // ---- Internal Standalone Implementations ----

    private static final class StandaloneLegacyHostOps implements SnbtHostOps {
        @Override
        public NbtValue parseLeaf(String rawSlice) {
            if (!isPlainUnquotedSlice(rawSlice)) {
                return null;
            }
            NbtValue num = StandaloneParsers.parseLegacyNumberOrBool(rawSlice, true);
            return num != null ? num : new NbtValue.NbtString(rawSlice);
        }

        @Override
        public NbtValue parseQuotedString(String rawQuotedSlice) {
            String s = StandaloneParsers.parseQuotedString(rawQuotedSlice, true);
            return s != null ? new NbtValue.NbtString(s) : null;
        }

        @Override
        public NbtValue parseTypedArrayElement(char arrayType, String rawSlice) {
            NbtValue el = parseLeaf(rawSlice);
            if (el == null) return null;
            return switch (arrayType) {
                case 'B' -> (el instanceof NbtValue.NbtByte) ? el : null;
                case 'I' -> (el instanceof NbtValue.NbtInt) ? el : null;
                case 'L' -> (el instanceof NbtValue.NbtLong) ? el : null;
                default -> null;
            };
        }

        @Override
        public NbtValue buildList(List<NbtValue> elements) {
            if (!SnbtHostOps.isHomogeneousList(elements)) {
                return null;
            }
            return new NbtValue.NbtList(elements);
        }

        @Override
        public NbtValue buildTypedArray(char arrayType, List<NbtValue> elements) {
            return StandaloneParsers.buildStrictTypedArray(arrayType, elements, false);
        }

        @Override
        public boolean supportsBuiltinOps() {
            return false;
        }

        @Override
        public boolean allowsTrailingCommas() {
            return true;
        }
    }

    private static final class StandaloneCompatHostOps implements SnbtHostOps {
        @Override
        public NbtValue parseLeaf(String rawSlice) {
            if (!isPlainUnquotedSlice(rawSlice)) {
                return null;
            }
            NbtValue num = StandaloneParsers.parseLegacyNumberOrBool(rawSlice, false);
            return num != null ? num : new NbtValue.NbtString(rawSlice);
        }

        @Override
        public NbtValue parseQuotedString(String rawQuotedSlice) {
            String s = StandaloneParsers.parseQuotedString(rawQuotedSlice, false);
            return s != null ? new NbtValue.NbtString(s) : null;
        }

        @Override
        public NbtValue parseTypedArrayElement(char arrayType, String rawSlice) {
            NbtValue el = parseLeaf(rawSlice);
            if (el == null) return null;
            return switch (arrayType) {
                case 'B' -> {
                    if (el instanceof NbtValue.NbtByte) yield el;
                    if (el instanceof NbtValue.NbtInt ni
                            && ni.value() >= Byte.MIN_VALUE && ni.value() <= Byte.MAX_VALUE) {
                        yield new NbtValue.NbtByte((byte) ni.value());
                    }
                    yield null;
                }
                case 'I' -> (el instanceof NbtValue.NbtInt) ? el : null;
                case 'L' -> {
                    if (el instanceof NbtValue.NbtLong) yield el;
                    if (el instanceof NbtValue.NbtInt ni) yield new NbtValue.NbtLong(ni.value());
                    yield null;
                }
                default -> null;
            };
        }

        @Override
        public NbtValue buildList(List<NbtValue> elements) {
            return elements != null ? new NbtValue.NbtList(elements) : null;
        }

        @Override
        public NbtValue buildTypedArray(char arrayType, List<NbtValue> elements) {
            return StandaloneParsers.buildStrictTypedArray(arrayType, elements, true);
        }

        @Override
        public boolean supportsBuiltinOps() {
            return false;
        }

        @Override
        public boolean allowsTrailingCommas() {
            return true;
        }
    }

    private static final class StandaloneSnbt2HostOps implements SnbtHostOps {
        @Override
        public NbtValue parseLeaf(String rawSlice) {
            if (rawSlice == null || rawSlice.isEmpty()) {
                return null;
            }
            if (rawSlice.equals("true")) {
                return NbtValue.NbtByte.of(true);
            }
            if (rawSlice.equals("false")) {
                return NbtValue.NbtByte.of(false);
            }
            int openParen = rawSlice.indexOf('(');
            if (openParen >= 0) {
                return StandaloneParsers.parseBuiltinOp(rawSlice, openParen, this);
            }
            if (!isPlainUnquotedSlice(rawSlice)) {
                return null;
            }
            char first = rawSlice.charAt(0);
            if (StandaloneParsers.canStartNumber(first)) {
                return StandaloneParsers.parseSnbt2Number(rawSlice);
            }
            return new NbtValue.NbtString(rawSlice);
        }

        @Override
        public NbtValue parseQuotedString(String rawQuotedSlice) {
            String s = StandaloneParsers.parseQuotedString(rawQuotedSlice, false);
            return s != null ? new NbtValue.NbtString(s) : null;
        }

        @Override
        public NbtValue parseTypedArrayElement(char arrayType, String rawSlice) {
            if (!isPlainUnquotedSlice(rawSlice)) {
                return null;
            }
            if (!StandaloneParsers.canStartNumber(rawSlice.charAt(0))) {
                return null;
            }
            return StandaloneParsers.parseSnbt2TypedArrayElement(arrayType, rawSlice);
        }

        @Override
        public NbtValue buildList(List<NbtValue> elements) {
            return elements != null ? new NbtValue.NbtList(elements) : null;
        }

        @Override
        public NbtValue buildTypedArray(char arrayType, List<NbtValue> elements) {
            if (elements == null) return null;
            if (arrayType == 'B') {
                byte[] out = new byte[elements.size()];
                for (int i = 0; i < elements.size(); i++) {
                    if (elements.get(i) instanceof NbtValue.NbtByte b) {
                        out[i] = b.value();
                    } else {
                        return null;
                    }
                }
                return NbtValue.NbtList.byteArray(out);
            }
            if (arrayType == 'I') {
                int[] out = new int[elements.size()];
                for (int i = 0; i < elements.size(); i++) {
                    NbtValue el = elements.get(i);
                    if (el instanceof NbtValue.NbtInt ni) out[i] = ni.value();
                    else if (el instanceof NbtValue.NbtByte nb) out[i] = nb.value();
                    else if (el instanceof NbtValue.NbtShort ns) out[i] = ns.value();
                    else return null;
                }
                return new NbtValue.NbtIntArray(out);
            }
            if (arrayType == 'L') {
                long[] out = new long[elements.size()];
                for (int i = 0; i < elements.size(); i++) {
                    NbtValue el = elements.get(i);
                    if (el instanceof NbtValue.NbtLong nl) out[i] = nl.value();
                    else if (el instanceof NbtValue.NbtInt ni) out[i] = ni.value();
                    else if (el instanceof NbtValue.NbtShort ns) out[i] = ns.value();
                    else if (el instanceof NbtValue.NbtByte nb) out[i] = nb.value();
                    else return null;
                }
                return NbtValue.NbtList.longArray(out);
            }
            return null;
        }

        @Override
        public boolean supportsBuiltinOps() {
            return true;
        }

        @Override
        public boolean allowsTrailingCommas() {
            return true;
        }

        @Override
        public boolean allowsTypedArrayHeaderWhitespace() {
            return true;
        }
    }

    private static boolean isPlainUnquotedSlice(String rawSlice) {
        if (rawSlice == null || rawSlice.isEmpty()) {
            return false;
        }
        for (int i = 0; i < rawSlice.length(); i++) {
            if (!GrammarSupport.isUnquotedChar(rawSlice.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    /** Standalone zero-MC-dependency SNBT leaf/string/array helpers. */
    private static final class StandaloneParsers {
        private StandaloneParsers() {}

        static boolean canStartNumber(char c) {
            return (c >= '0' && c <= '9') || c == '+' || c == '-' || c == '.';
        }

        static NbtValue buildStrictTypedArray(char kind, List<NbtValue> elements, boolean permissiveIntCoercion) {
            if (elements == null) return null;
            if (kind == 'I') {
                int[] ints = new int[elements.size()];
                for (int i = 0; i < elements.size(); i++) {
                    if (elements.get(i) instanceof NbtValue.NbtInt ni) {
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
                    } else if (permissiveIntCoercion && el instanceof NbtValue.NbtInt ni
                            && ni.value() >= Byte.MIN_VALUE && ni.value() <= Byte.MAX_VALUE) {
                        bytes[i] = (byte) ni.value();
                    } else {
                        return null;
                    }
                }
                return NbtValue.NbtList.byteArray(bytes);
            }
            if (kind == 'L') {
                long[] longs = new long[elements.size()];
                for (int i = 0; i < elements.size(); i++) {
                    NbtValue el = elements.get(i);
                    if (el instanceof NbtValue.NbtLong l) {
                        longs[i] = l.value();
                    } else if (permissiveIntCoercion && el instanceof NbtValue.NbtInt ni) {
                        longs[i] = ni.value();
                    } else {
                        return null;
                    }
                }
                return NbtValue.NbtList.longArray(longs);
            }
            return null;
        }

        static String parseQuotedString(String raw, boolean legacyEscapes) {
            if (raw == null || raw.length() < 2) {
                return null;
            }
            char quote = raw.charAt(0);
            if ((quote != '"' && quote != '\'') || raw.charAt(raw.length() - 1) != quote) {
                return null;
            }
            int end = raw.length() - 1;
            StringBuilder sb = new StringBuilder(end - 1);
            int i = 1;
            while (i < end) {
                char c = raw.charAt(i++);
                if (c == quote) {
                    return null;
                }
                if (c == '\\') {
                    if (i >= end) {
                        return null;
                    }
                    char esc = raw.charAt(i++);
                    if (legacyEscapes) {
                        if (esc == '\\' || esc == quote) {
                            sb.append(esc);
                        } else {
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
                            int cp = readHex(raw, i, end, 2);
                            if (cp < 0) return null;
                            i += 2;
                            sb.append((char) cp);
                        }
                        case 'u' -> {
                            int cp = readHex(raw, i, end, 4);
                            if (cp < 0) return null;
                            i += 4;
                            sb.append((char) cp);
                        }
                        case 'U' -> {
                            int cp = readHex(raw, i, end, 8);
                            if (cp < 0 || !Character.isValidCodePoint(cp)) return null;
                            i += 8;
                            sb.appendCodePoint(cp);
                        }
                        case 'N' -> {
                            if (i >= end || raw.charAt(i) != '{') return null;
                            int close = raw.indexOf('}', i + 1);
                            if (close < 0 || close >= end) return null;
                            String name = raw.substring(i + 1, close);
                            if (name.isEmpty()) return null;
                            try {
                                sb.appendCodePoint(Character.codePointOf(name));
                            } catch (IllegalArgumentException ignored) {
                                return null;
                            }
                            i = close + 1;
                        }
                        default -> {
                            return null;
                        }
                    }
                } else {
                    if (!legacyEscapes && (c == '\n' || c == '\r')) {
                        return null;
                    }
                    sb.append(c);
                }
            }
            return sb.toString();
        }

        private static int readHex(String s, int start, int limit, int count) {
            if (start + count > limit) {
                return -1;
            }
            int val = 0;
            for (int i = 0; i < count; i++) {
                int d = GrammarSupport.hexDigit(s.charAt(start + i));
                if (d < 0) return -1;
                val = (val << 4) | d;
            }
            return val;
        }

        static NbtValue parseLegacyNumberOrBool(String token, boolean strict1211) {
            int len = token.length();
            if (len == 0) return null;
            if (token.equals("true")) return NbtValue.NbtByte.of(true);
            if (token.equals("false")) return NbtValue.NbtByte.of(false);
            char last = token.charAt(len - 1);
            try {
                if (last == 'b' || last == 'B') {
                    String body = token.substring(0, len - 1);
                    if (!isDecimalInt(body, strict1211)) return null;
                    return new NbtValue.NbtByte(Byte.parseByte(body));
                }
                if (last == 's' || last == 'S') {
                    String body = token.substring(0, len - 1);
                    if (!isDecimalInt(body, strict1211)) return null;
                    return new NbtValue.NbtShort(Short.parseShort(body));
                }
                if (last == 'l' || last == 'L') {
                    String body = token.substring(0, len - 1);
                    if (!isDecimalInt(body, strict1211)) return null;
                    return new NbtValue.NbtLong(Long.parseLong(body));
                }
                if (last == 'f' || last == 'F') {
                    String body = token.substring(0, len - 1);
                    if (!isDecimalFloat(body, false, false)) return null;
                    float v = Float.parseFloat(body);
                    return Float.isFinite(v) ? new NbtValue.NbtFloat(v) : null;
                }
                if (last == 'd' || last == 'D') {
                    String body = token.substring(0, len - 1);
                    if (!isDecimalFloat(body, false, false)) return null;
                    double v = Double.parseDouble(body);
                    return Double.isFinite(v) ? new NbtValue.NbtDouble(v) : null;
                }
                if (isDecimalInt(token, strict1211)) {
                    return new NbtValue.NbtInt(Integer.parseInt(token));
                }
                if (isDecimalFloat(token, true, strict1211)) {
                    double v = Double.parseDouble(token);
                    return Double.isFinite(v) ? new NbtValue.NbtDouble(v) : null;
                }
            } catch (NumberFormatException ignored) {
                return null;
            }
            return null;
        }

        private static boolean isDecimalInt(String s, boolean forbidLeadingZero) {
            int len = s.length();
            if (len == 0) return false;
            int i = 0;
            char c0 = s.charAt(0);
            if (c0 == '+' || c0 == '-') {
                i = 1;
                if (i == len) return false;
            }
            if (forbidLeadingZero && len - i > 1 && s.charAt(i) == '0') {
                return false;
            }
            for (; i < len; i++) {
                char c = s.charAt(i);
                if (c < '0' || c > '9') return false;
            }
            return true;
        }

        private static boolean isDecimalFloat(String s, boolean requireDotOrExp, boolean requireDotWhenNoSuffix) {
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
            if (intDigits == 0 && fracDigits == 0) return false;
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
                if (expDigits == 0) return false;
            }
            if (i != len) return false;
            if (requireDotWhenNoSuffix && !hasDot) return false;
            return !requireDotOrExp || hasDot || hasExp;
        }

        static NbtValue parseBuiltinOp(String raw, int openParen, SnbtHostOps self) {
            if (openParen == 0 || raw.charAt(raw.length() - 1) != ')') {
                return null;
            }
            String opName = raw.substring(0, openParen);
            String inner = raw.substring(openParen + 1, raw.length() - 1).trim();
            if ("uuid".equals(opName)) {
                NbtValue strVal = self.parseQuotedString(inner);
                if (!(strVal instanceof NbtValue.NbtString ns)) {
                    return null;
                }
                try {
                    UUID u = UUID.fromString(ns.value());
                    long msb = u.getMostSignificantBits();
                    long lsb = u.getLeastSignificantBits();
                    return new NbtValue.NbtIntArray(new int[]{
                            (int) (msb >>> 32), (int) msb,
                            (int) (lsb >>> 32), (int) lsb
                    });
                } catch (IllegalArgumentException ignored) {
                    return null;
                }
            }
            if ("bool".equals(opName)) {
                if (inner.isEmpty()) return null;
                NbtValue arg = self.parseLeaf(inner);
                if (arg == null || !arg.isNumeric()) {
                    return null;
                }
                boolean truthy = switch (arg) {
                    case NbtValue.NbtByte b -> b.value() != 0;
                    case NbtValue.NbtShort s -> s.value() != 0;
                    case NbtValue.NbtInt i -> i.value() != 0;
                    case NbtValue.NbtLong l -> l.value() != 0L;
                    case NbtValue.NbtFloat f -> f.value() != 0.0f;
                    case NbtValue.NbtDouble d -> d.value() != 0.0;
                    default -> false;
                };
                return NbtValue.NbtByte.of(truthy);
            }
            return null;
        }

        static NbtValue parseSnbt2Number(String raw) {
            NbtValue intVal = parseSnbt2Integer(raw, 'I', false);
            if (intVal != null) {
                return intVal;
            }
            return parseSnbt2Float(raw);
        }

        static NbtValue parseSnbt2TypedArrayElement(char arrayType, String raw) {
            NbtValue v = parseSnbt2Integer(raw, arrayType, true);
            if (v == null) return null;
            return switch (arrayType) {
                case 'B' -> (v instanceof NbtValue.NbtByte) ? v : null;
                case 'I' -> switch (v) {
                    case NbtValue.NbtInt ni -> ni;
                    case NbtValue.NbtByte nb -> new NbtValue.NbtInt(nb.value());
                    case NbtValue.NbtShort ns -> new NbtValue.NbtInt(ns.value());
                    default -> null;
                };
                case 'L' -> switch (v) {
                    case NbtValue.NbtLong nl -> nl;
                    case NbtValue.NbtInt ni -> new NbtValue.NbtLong(ni.value());
                    case NbtValue.NbtShort ns -> new NbtValue.NbtLong(ns.value());
                    case NbtValue.NbtByte nb -> new NbtValue.NbtLong(nb.value());
                    default -> null;
                };
                default -> null;
            };
        }

        private static NbtValue parseSnbt2Integer(String raw, char defaultType, boolean enforceArrayAllowed) {
            int len = raw.length();
            if (len == 0) return null;
            int idx = 0;
            boolean negative = false;
            char c0 = raw.charAt(0);
            if (c0 == '+' || c0 == '-') {
                negative = (c0 == '-');
                idx = 1;
                if (idx >= len) return null;
            }
            int base = 10;
            if (idx + 1 < len && raw.charAt(idx) == '0') {
                char next = raw.charAt(idx + 1);
                if (next == 'x' || next == 'X') {
                    base = 16;
                    idx += 2;
                } else if (next == 'b' || next == 'B') {
                    base = 2;
                    idx += 2;
                }
            }
            int end = len;
            char explicitType = 0;
            char explicitSign = 0;
            if (base == 16) {
                int suffixStart = end;
                while (suffixStart > idx && !isHexOrUnderscore(raw.charAt(suffixStart - 1))) {
                    suffixStart--;
                }
                int suffixLen = end - suffixStart;
                if (suffixLen == 1) {
                    char ch = Character.toLowerCase(raw.charAt(suffixStart));
                    if (ch == 's' || ch == 'i' || ch == 'l') {
                        explicitType = Character.toUpperCase(ch);
                        end = suffixStart;
                    } else if (ch == 'u') {
                        explicitSign = 'u';
                        end = suffixStart;
                    } else {
                        return null;
                    }
                } else if (suffixLen == 2) {
                    char s0 = Character.toLowerCase(raw.charAt(suffixStart));
                    char s1 = Character.toLowerCase(raw.charAt(suffixStart + 1));
                    if ((s0 == 'u' || s0 == 's') && (s1 == 'b' || s1 == 's' || s1 == 'i' || s1 == 'l')) {
                        explicitSign = s0;
                        explicitType = Character.toUpperCase(s1);
                        end = suffixStart;
                    } else {
                        return null;
                    }
                } else if (suffixLen > 2) {
                    return null;
                }
                if (suffixLen == 0 && end - idx >= 2) {
                    char last = Character.toLowerCase(raw.charAt(end - 1));
                    char prev = Character.toLowerCase(raw.charAt(end - 2));
                    if ((prev == 'u' || prev == 's') && last == 'b') {
                        explicitSign = prev;
                        explicitType = 'B';
                        end -= 2;
                    }
                }
            } else {
                int suffixStart = end;
                while (suffixStart > idx && isAsciiLetter(raw.charAt(suffixStart - 1))) {
                    suffixStart--;
                }
                int suffixLen = end - suffixStart;
                if (suffixLen == 1) {
                    char ch = Character.toLowerCase(raw.charAt(suffixStart));
                    if (ch == 'b' || ch == 's' || ch == 'i' || ch == 'l') {
                        explicitType = Character.toUpperCase(ch);
                        end = suffixStart;
                    } else if (ch == 'u') {
                        explicitSign = 'u';
                        end = suffixStart;
                    } else {
                        return null;
                    }
                } else if (suffixLen == 2) {
                    char s0 = Character.toLowerCase(raw.charAt(suffixStart));
                    char s1 = Character.toLowerCase(raw.charAt(suffixStart + 1));
                    if ((s0 == 'u' || s0 == 's') && (s1 == 'b' || s1 == 's' || s1 == 'i' || s1 == 'l')) {
                        explicitSign = s0;
                        explicitType = Character.toUpperCase(s1);
                        end = suffixStart;
                    } else {
                        return null;
                    }
                } else if (suffixLen > 2) {
                    return null;
                }
            }

            if (end <= idx) return null;
            String digitsRaw = raw.substring(idx, end);
            String cleaned = cleanUnderscoredDigits(digitsRaw, base);
            if (cleaned == null) return null;
            if (base == 10 && cleaned.length() > 1 && cleaned.charAt(0) == '0') {
                return null;
            }

            char type = explicitType != 0 ? explicitType : defaultType;
            if (enforceArrayAllowed) {
                boolean allowed = switch (defaultType) {
                    case 'B' -> type == 'B';
                    case 'I' -> type == 'I' || type == 'B' || type == 'S';
                    case 'L' -> type == 'L' || type == 'I' || type == 'B' || type == 'S';
                    default -> false;
                };
                if (!allowed) return null;
            }

            boolean signed = explicitSign != 0 ? (explicitSign == 's') : (base == 10);
            if (!signed && negative) {
                return null;
            }
            String parseStr = negative ? ("-" + cleaned) : cleaned;
            try {
                if (signed) {
                    return switch (type) {
                        case 'B' -> new NbtValue.NbtByte(Byte.parseByte(parseStr, base));
                        case 'S' -> new NbtValue.NbtShort(Short.parseShort(parseStr, base));
                        case 'I' -> new NbtValue.NbtInt(Integer.parseInt(parseStr, base));
                        case 'L' -> new NbtValue.NbtLong(Long.parseLong(parseStr, base));
                        default -> null;
                    };
                } else {
                    return switch (type) {
                        case 'B' -> {
                            int v = Integer.parseUnsignedInt(cleaned, base);
                            if (v > 0xFF) yield null;
                            yield new NbtValue.NbtByte((byte) v);
                        }
                        case 'S' -> {
                            int v = Integer.parseUnsignedInt(cleaned, base);
                            if (v > 0xFFFF) yield null;
                            yield new NbtValue.NbtShort((short) v);
                        }
                        case 'I' -> new NbtValue.NbtInt(Integer.parseUnsignedInt(cleaned, base));
                        case 'L' -> new NbtValue.NbtLong(Long.parseUnsignedLong(cleaned, base));
                        default -> null;
                    };
                }
            } catch (NumberFormatException ignored) {
                return null;
            }
        }

        private static NbtValue parseSnbt2Float(String raw) {
            int len = raw.length();
            if (len == 0) return null;
            char last = raw.charAt(len - 1);
            boolean isFloat = (last == 'f' || last == 'F');
            boolean isDoubleSuffix = (last == 'd' || last == 'D');
            String body = (isFloat || isDoubleSuffix) ? raw.substring(0, len - 1) : raw;
            if (body.isEmpty()) return null;

            int i = 0;
            int n = body.length();
            char c0 = body.charAt(0);
            if (c0 == '+' || c0 == '-') {
                i = 1;
                if (i >= n) return null;
            }
            int intStart = i;
            while (i < n && (isDigit(body.charAt(i)) || body.charAt(i) == '_')) i++;
            String intPart = body.substring(intStart, i);
            if (!intPart.isEmpty() && cleanUnderscoredDigits(intPart, 10) == null) return null;

            boolean hasDot = false;
            String fracPart = "";
            if (i < n && body.charAt(i) == '.') {
                hasDot = true;
                i++;
                int fracStart = i;
                while (i < n && (isDigit(body.charAt(i)) || body.charAt(i) == '_')) i++;
                fracPart = body.substring(fracStart, i);
                if (!fracPart.isEmpty() && cleanUnderscoredDigits(fracPart, 10) == null) return null;
            }
            if (intPart.isEmpty() && fracPart.isEmpty()) return null;

            boolean hasExp = false;
            String expPart = "";
            char expSign = 0;
            if (i < n && (body.charAt(i) == 'e' || body.charAt(i) == 'E')) {
                hasExp = true;
                i++;
                if (i < n && (body.charAt(i) == '+' || body.charAt(i) == '-')) {
                    expSign = body.charAt(i++);
                }
                int expStart = i;
                while (i < n && (isDigit(body.charAt(i)) || body.charAt(i) == '_')) i++;
                expPart = body.substring(expStart, i);
                if (expPart.isEmpty() || cleanUnderscoredDigits(expPart, 10) == null) return null;
            }
            if (i != n) return null;
            if (!isFloat && !isDoubleSuffix && !hasDot && !hasExp) return null;

            StringBuilder clean = new StringBuilder(n);
            if (c0 == '+' || c0 == '-') clean.append(c0);
            if (!intPart.isEmpty()) clean.append(intPart.replace("_", ""));
            if (hasDot) clean.append('.');
            if (!fracPart.isEmpty()) clean.append(fracPart.replace("_", ""));
            if (hasExp) {
                clean.append('e');
                if (expSign != 0) clean.append(expSign);
                clean.append(expPart.replace("_", ""));
            }
            try {
                if (isFloat) {
                    float f = Float.parseFloat(clean.toString());
                    return Float.isFinite(f) ? new NbtValue.NbtFloat(f) : null;
                }
                double d = Double.parseDouble(clean.toString());
                return Double.isFinite(d) ? new NbtValue.NbtDouble(d) : null;
            } catch (NumberFormatException ignored) {
                return null;
            }
        }

        private static String cleanUnderscoredDigits(String s, int base) {
            int n = s.length();
            if (n == 0 || s.charAt(0) == '_' || s.charAt(n - 1) == '_') {
                return null;
            }
            StringBuilder sb = null;
            for (int i = 0; i < n; i++) {
                char c = s.charAt(i);
                if (c == '_') {
                    if (sb == null) {
                        sb = new StringBuilder(n);
                        sb.append(s, 0, i);
                    }
                    continue;
                }
                if (!isDigitInBase(c, base)) {
                    return null;
                }
                if (sb != null) {
                    sb.append(c);
                }
            }
            return sb != null ? sb.toString() : s;
        }

        private static boolean isDigit(char c) {
            return c >= '0' && c <= '9';
        }

        private static boolean isAsciiLetter(char c) {
            return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
        }

        private static boolean isHexOrUnderscore(char c) {
            return c == '_' || GrammarSupport.hexDigit(c) >= 0;
        }

        private static boolean isDigitInBase(char c, int base) {
            if (base == 2) return c == '0' || c == '1';
            if (base == 10) return c >= '0' && c <= '9';
            return GrammarSupport.hexDigit(c) >= 0;
        }
    }
}
